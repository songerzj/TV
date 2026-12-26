package com.fongmi.android.tv.source

import com.fongmi.android.tv.bean.Episode
import com.fongmi.android.tv.bean.Flag
import com.fongmi.android.tv.bean.History
import com.fongmi.android.tv.bean.Vod
import com.fongmi.android.tv.db.AppDatabase
import com.fongmi.android.tv.sync.lan.LanHistoryMapper
import java.text.Normalizer
import java.util.Locale

/**
 * Pure-JVM matching and progress-preservation policy for resuming TV library history,
 * including records synced from mobile or LAN/WebDAV (where episodeUrl is cleared and
 * TMDB mediaSeason/mediaEpisode coordinates may be absent) and cloud-drive sources that
 * rotate signed playback URLs on refresh.
 */
object LibraryResumePolicy {

    private val NON_SEASON_QUALIFIER_SUFFIX = Regex(
        "(?i)(?:^|[\\s:：\\-–—·/._(\\[【])(?:part|cour|vol(?:ume)?|ch(?:apter)?|ep(?:isode)?|no\\.?|act|stage|phase)[\\s.:：\\-–—·_]*(?:[1-9][0-9]?|I{1,3}|IV|V|VI{0,3}|IX|X|[ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ])\\s*$"
    )
    private val TRAILING_SEASON_NUMBER = Regex("(?<=[^\\p{ASCII}\\s\\d])[\\s:：\\-–—·]*([1-9][0-9]?)\\s*$")
    private val SEASON_WORD_ROMAN = Regex("(?i)(?:^|\\s)season\\s+(I{1,3}|IV|V|VI{0,3}|IX|X)\\s*$")
    private val TRAILING_UNICODE_ROMAN = Regex("(?:(?<=[\\s:：\\-–—·])|(?<=[^\\p{ASCII}\\s\\d]))([ⅡⅢⅣⅤⅥⅦⅧⅨⅩ])\\s*$")
    private val TRAILING_SEASON_ROMAN = Regex("(?:(?<=[\\s:：\\-–—·])|(?<=[^\\p{ASCII}\\s\\d]))(II|III|IV|VI|VII|VIII|IX)\\s*$")

    @JvmStatic
    fun hasSavedEpisode(history: History?): Boolean =
        history != null && (history.episodeUrl.isNotEmpty() || history.vodRemarks.isNotEmpty())

    @JvmStatic
    fun impliesSeries(history: History?): Boolean {
        if (history == null) return false
        if (history.mediaEpisode != null) return true
        if (history.isEpisodeLabelGenerated || history.vodRemarks.isEmpty()) return false
        val label = history.episode.label
        return !label.isPreview && (label.isSingleEpisode || label.isVariety || label.part().isNotEmpty())
    }

    @JvmStatic
    fun canFallbackAcrossSites(history: History?): Boolean {
        if (history == null) return false
        if (history.mediaEpisode != null) return true
        if (history.isEpisodeLabelGenerated || history.vodRemarks.isEmpty()) return false
        val label = history.episode.label
        return label.isApiSafe || (label.isVariety && !label.isPreview && !label.isAmbiguous)
    }

    @JvmStatic
    fun resolveSeason(history: History?): Int? {
        if (history == null) return null
        if (history.mediaSeason != null) return history.mediaSeason
        if (!history.isEpisodeLabelGenerated && history.vodRemarks.isNotEmpty()) {
            history.episode.label.season()?.let { return it }
        }
        val name = history.vodName.orEmpty()
        if (name.isNotEmpty()) {
            EpisodeLabelParser.parse(name).season()?.let { return it }
            if (impliesSeries(history) || history.mediaRef.startsWith("tmdb:tv:")) {
                extractTrailingSeason(name)?.let { return it }
            }
        }
        return null
    }

    @JvmStatic
    fun resolveEpisodeNumber(history: History?): Int? {
        if (history == null) return null
        if (history.mediaEpisode != null) return history.mediaEpisode
        if (history.isEpisodeLabelGenerated || history.vodRemarks.isEmpty()) return null
        val label = history.episode.label
        return if (label.isApiSafe) label.number() else null
    }

    @JvmStatic
    fun matchesCoordinate(history: History?, season: Int?, episode: Int?): Boolean {
        if (history == null || episode == null) return false
        if (history.mediaSeason != null && history.mediaEpisode != null) {
            return history.mediaSeason == season && history.mediaEpisode == episode
        }
        val resolvedEpisode = resolveEpisodeNumber(history) ?: return false
        if (resolvedEpisode != episode) return false
        val resolvedSeason = resolveSeason(history) ?: 1
        return season == null || resolvedSeason == season
    }

    @JvmStatic
    fun isPreviousSourceForSeason(source: Vod?, history: History?, season: Int?): Boolean {
        if (source == null || history == null) return false
        if (history.siteKey.isEmpty() || history.vodId.isEmpty()) return false
        if (source.siteKey != history.siteKey || source.id != history.vodId) return false
        if (season == null) return true
        val savedSeason = resolveSeason(history) ?: return true
        return savedSeason == season
    }

    @JvmStatic
    fun matchesFlagAndEpisode(history: History?, source: Vod?, flag: Flag?, episode: Episode?): Boolean {
        if (history == null || flag == null || episode == null) return false
        val savedFlag = history.vodFlag.orEmpty()
        if (savedFlag.isNotEmpty() && savedFlag != flag.flag) return false
        return matchesEpisodeInFlag(history, source, flag, episode)
    }

    @JvmStatic
    fun matchesEpisodeInFlag(history: History?, source: Vod?, flag: Flag?, episode: Episode?): Boolean {
        if (history == null || flag == null || episode == null) return false
        val savedUrl = history.episodeUrl
        if (savedUrl.isNotEmpty()) {
            if (episode.url == savedUrl) return true
            // When the exact saved URL still exists in this flag, never transfer progress to a sibling file.
            if (flag.episodes.any { it.url == savedUrl }) return false
        }
        val savedName = history.vodRemarks.trim()
        if (savedName.isEmpty()) return false
        if (episode.name.trim().equals(savedName, ignoreCase = true)) {
            val matchingUrls = flag.episodes
                .filter { it.name.trim().equals(savedName, ignoreCase = true) && it.url.isNotEmpty() }
                .map { it.url }
                .distinct()
            if (matchingUrls.size == 1) return true
        }
        if (!history.isEpisodeLabelGenerated) {
            val sourceSeason = SmartSourceSelector.implicitEpisodeSeason(source)
            val target = EpisodeTarget.of(history.episode, resolveSeason(history) ?: sourceSeason)
            val matched = SmartSourceSelector.findEpisode(flag, target, sourceSeason)
            if (matched != null && matched.url == episode.url && matched.name == episode.name) return true
        }
        return false
    }

    private val NON_VIDEO_FILE = Regex("(?i)\\.(?:srt|ass|ssa|vtt|sub|idx|lrc|torrent)(?=\\s*(?:$|[\\[（(【]))")

    @JvmStatic
    fun canRelaxBareSeason(source: Vod?, targetSeason: Int?): Boolean {
        if (source == null || targetSeason == null || targetSeason == 1) return false
        return MediaMatcher.identity(source).season == null && SmartSourceSelector.implicitEpisodeSeason(source) == 1
    }

    @JvmStatic
    fun matchesPreparedEpisode(
        history: History?,
        target: EpisodeTarget?,
        season: Int?,
        source: Vod?,
        flag: Flag?,
        episode: Episode?
    ): Boolean {
        if (history == null || source == null || flag == null || episode == null) return false
        if (source.siteKey != history.siteKey || source.id != history.vodId) return false
        val sourceSeason = SmartSourceSelector.implicitEpisodeSeason(source)
        if (target != null && !historyMatchesTarget(history, target, season, sourceSeason)) return false
        if (matchesEpisodeInFlag(history, source, flag, episode)) return true
        if (target != null) {
            val effectiveSeason = target.season ?: season
            if (canRelaxBareSeason(source, effectiveSeason) && target.matches(episode, effectiveSeason)) return true
        }
        return false
    }

    @JvmStatic
    @JvmOverloads
    fun selectSavedEpisode(
        source: Vod?,
        history: History?,
        movie: Boolean,
        target: EpisodeTarget?,
        season: Int?,
        excludedFlags: Set<String> = emptySet()
    ): SmartSourceSelector.FlagSelection? {
        if (source == null || history == null || source.flags.isEmpty()) return null
        val activeFlags = if (excludedFlags.isEmpty()) {
            source.flags
        } else {
            source.flags.filter { it.flag !in excludedFlags }
        }
        if (activeFlags.isEmpty()) return null

        val flagName = history.vodFlag.orEmpty()
        val sourceSeason = SmartSourceSelector.implicitEpisodeSeason(source)
        val orderedFlags = orderFlagsForHistory(activeFlags, flagName)

        if (!movie && target != null) {
            if (!historyMatchesTarget(history, target, season, sourceSeason)) return null

            // 1. Exact saved URL on the saved source (preferring saved flag).
            if (history.episodeUrl.isNotEmpty()) {
                val byUrl = findSavedUrlSelection(orderedFlags, history.episodeUrl, history.vodRemarks, rejectPreview = true)
                if (byUrl != null && !contradictsTargetNumber(byUrl.episode(), target, history)) {
                    return byUrl
                }
            }

            // 2. Exact or trimmed case-insensitive saved label on the saved flag.
            if (history.vodRemarks.isNotEmpty() && flagName.isNotEmpty()) {
                val savedFlag = activeFlags.firstOrNull { it.flag == flagName }
                if (savedFlag != null) {
                    val byLabel = findUniqueLabelInFlag(savedFlag, history.vodRemarks, rejectPreview = true)
                    if (byLabel != null && !contradictsTargetNumber(byLabel.episode(), target, history)) {
                        return byLabel
                    }
                }
            }

            // 3. When the saved flag was renamed, omitted, or failed playback, match unique saved label across active flags.
            // Never transfer generated positional labels (e.g. "05") across unrelated flags.
            val savedFlagPresent = flagName.isNotEmpty() && activeFlags.any { it.flag == flagName }
            if (history.vodRemarks.isNotEmpty() && !history.isEpisodeLabelGenerated && (!savedFlagPresent || flagName.isEmpty())) {
                for (flag in orderedFlags) {
                    val byLabel = findUniqueLabelInFlag(flag, history.vodRemarks, rejectPreview = true)
                    if (byLabel != null && !contradictsTargetNumber(byLabel.episode(), target, history)) {
                        return byLabel
                    }
                }
            }

            // 4. Saved-flag-first matching with optional bare-season relaxation, variant/part target, and edition disambiguation.
            val candidateSeasons = ArrayList<Int?>(2)
            candidateSeasons.add(sourceSeason)
            val fallbackSeason = target.season ?: season
            if (canRelaxBareSeason(source, fallbackSeason)) {
                candidateSeasons.add(fallbackSeason)
            }
            for (effectiveSeason in candidateSeasons) {
                val historyTarget = if (!history.isEpisodeLabelGenerated && history.vodRemarks.isNotEmpty()) {
                    EpisodeTarget.of(history.episode, effectiveSeason)
                } else {
                    null
                }
                for (flag in orderedFlags) {
                    val matched = SmartSourceSelector.findEpisode(flag, target, effectiveSeason)
                    if (matched != null && !matched.label.isPreview) {
                        return SmartSourceSelector.FlagSelection(flag, matched, 500, flag.episodes.size)
                    }
                    if (historyTarget != null && !historyTarget.sameSelection(target)) {
                        val byHistoryTarget = SmartSourceSelector.findEpisode(flag, historyTarget, effectiveSeason)
                        if (byHistoryTarget != null && !byHistoryTarget.label.isPreview && !contradictsTargetNumber(byHistoryTarget, target, history)) {
                            return SmartSourceSelector.FlagSelection(flag, byHistoryTarget, 450, flag.episodes.size)
                        }
                    }
                    val disambiguated = disambiguateTargetInFlag(flag, target, effectiveSeason, history)
                    if (disambiguated != null) {
                        return SmartSourceSelector.FlagSelection(flag, disambiguated, 400, flag.episodes.size)
                    }
                }
            }
            return null
        }

        // Movie selection, or unhydrated non-TMDB resume where movie() defaulted to true before detail loaded.
        val hydratedMovie = isHydratedMovie(source)
        if (history.episodeUrl.isNotEmpty()) {
            val byUrl = findSavedUrlSelection(orderedFlags, history.episodeUrl, history.vodRemarks, rejectPreview = hydratedMovie)
            if (byUrl != null) return byUrl
        }
        if (history.vodRemarks.isNotEmpty() && flagName.isNotEmpty()) {
            val savedFlag = activeFlags.firstOrNull { it.flag == flagName }
            if (savedFlag != null) {
                val byLabel = findUniqueLabelInFlag(savedFlag, history.vodRemarks, rejectPreview = hydratedMovie)
                if (byLabel != null) return byLabel
            }
        }
        val savedFlagPresent = flagName.isNotEmpty() && activeFlags.any { it.flag == flagName }
        if (history.vodRemarks.isNotEmpty() && !history.isEpisodeLabelGenerated && (!savedFlagPresent || flagName.isEmpty())) {
            for (flag in orderedFlags) {
                val byLabel = findUniqueLabelInFlag(flag, history.vodRemarks, rejectPreview = hydratedMovie)
                if (byLabel != null) return byLabel
            }
        }
        if (history.vodRemarks.isNotEmpty() && !history.isEpisodeLabelGenerated) {
            val fallbackTarget = EpisodeTarget.of(history.episode, resolveSeason(history) ?: sourceSeason)
            for (flag in orderedFlags) {
                val episode = SmartSourceSelector.findEpisode(flag, fallbackTarget, sourceSeason)
                if (episode != null && (!hydratedMovie || !episode.label.isPreview)) {
                    return SmartSourceSelector.FlagSelection(flag, episode, 0, flag.episodes.size)
                }
            }
        }
        return null
    }

    private fun orderFlagsForHistory(flags: List<Flag>, flagName: String): List<Flag> {
        if (flags.size <= 1 || flagName.isEmpty()) return flags
        val trimmedTarget = flagName.trim()
        val normalizedTarget = normalizeFlagHint(trimmedTarget)
        return flags.sortedWith(
            compareBy<Flag> { flag ->
                val candidate = flag.flag
                val normalizedCandidate = normalizeFlagHint(candidate)
                when {
                    candidate == flagName -> 0
                    candidate.trim().equals(trimmedTarget, ignoreCase = true) -> 1
                    normalizedTarget.isNotEmpty() && normalizedCandidate.isNotEmpty() && normalizedCandidate == normalizedTarget -> 2
                    normalizedTarget.isNotEmpty() && normalizedCandidate.isNotEmpty()
                        && (normalizedCandidate.contains(normalizedTarget) || normalizedTarget.contains(normalizedCandidate)) -> 3
                    else -> 4
                }
            }
        )
    }

    private fun normalizeFlagHint(value: String): String =
        value.trim().lowercase(Locale.ROOT).replace(Regex("[\\s#\\-_()（）\\[\\]【】0-9]+$"), "")

    private fun findSavedUrlSelection(
        orderedFlags: List<Flag>,
        savedUrl: String,
        savedName: String,
        rejectPreview: Boolean
    ): SmartSourceSelector.FlagSelection? {
        for (flag in orderedFlags) {
            var exact: SmartSourceSelector.FlagSelection? = null
            var named: SmartSourceSelector.FlagSelection? = null
            var differentNames = false
            for (episode in flag.episodes) {
                if (episode.url != savedUrl) continue
                if (rejectPreview && episode.label.isPreview) continue
                val candidate = SmartSourceSelector.FlagSelection(flag, episode, 1000, flag.episodes.size)
                if (exact == null) {
                    exact = candidate
                } else if (!episode.name.trim().equals(exact.episode().name.trim(), ignoreCase = true)) {
                    differentNames = true
                }
                if (savedName.isNotEmpty() && episode.name.trim().equals(savedName.trim(), ignoreCase = true) && named == null) {
                    named = candidate
                }
            }
            if (named != null) return named
            if (exact != null && !differentNames) return exact
        }
        return null
    }

    private fun findUniqueLabelInFlag(
        flag: Flag,
        savedRemarks: String,
        rejectPreview: Boolean
    ): SmartSourceSelector.FlagSelection? {
        val trimmed = savedRemarks.trim()
        if (trimmed.isEmpty()) return null
        // Try exact name first, then trimmed case-insensitive.
        val exactMatches = flag.episodes.filter {
            it.url.isNotEmpty() && (!rejectPreview || !it.label.isPreview) && it.name == savedRemarks
        }
        if (exactMatches.isNotEmpty()) {
            val urls = exactMatches.map { it.url }.distinct()
            if (urls.size == 1) return SmartSourceSelector.FlagSelection(flag, exactMatches[0], 700, flag.episodes.size)
            return null
        }
        val ciMatches = flag.episodes.filter {
            it.url.isNotEmpty() && (!rejectPreview || !it.label.isPreview) && it.name.trim().equals(trimmed, ignoreCase = true)
        }
        if (ciMatches.isNotEmpty()) {
            val urls = ciMatches.map { it.url }.distinct()
            if (urls.size == 1) return SmartSourceSelector.FlagSelection(flag, ciMatches[0], 650, flag.episodes.size)
        }
        return null
    }

    private fun contradictsTargetNumber(episode: Episode, target: EpisodeTarget, history: History): Boolean {
        val targetNumber = target.number ?: return false
        val epLabel = episode.label
        if (episode.isGeneratedLabel || epLabel.isAmbiguous || epLabel.number() == null) return false
        if (epLabel.number() == targetNumber) return false
        val savedName = history.vodRemarks.trim()
        return savedName.isEmpty() || !episode.name.trim().equals(savedName, ignoreCase = true)
    }

    private fun disambiguateTargetInFlag(
        flag: Flag,
        target: EpisodeTarget,
        sourceSeason: Int?,
        history: History
    ): Episode? {
        val matches = flag.episodes.filter {
            it.url.isNotEmpty() && !it.label.isPreview && !NON_VIDEO_FILE.containsMatchIn(it.name) && target.matches(it, sourceSeason)
        }
        if (matches.isEmpty()) return null
        if (matches.size == 1) return matches[0]
        val savedName = history.vodRemarks.trim()
        if (savedName.isNotEmpty()) {
            val normalizedSaved = MediaMatcher.normalizedEpisodeName(savedName)
            val byName = matches.filter { MediaMatcher.normalizedEpisodeName(it.name) == normalizedSaved }
            if (byName.map { it.url }.distinct().size == 1) return byName[0]
        }
        val savedTags = editionTags(history.episode.label.edition())
        if (savedTags.isNotEmpty()) {
            var best: Episode? = null
            var bestScore = Int.MIN_VALUE
            for (candidate in matches) {
                val candidateTags = editionTags(candidate.label.edition())
                val overlap = candidateTags.intersect(savedTags).size
                if (overlap == 0) continue
                val extra = candidateTags.size - overlap
                val score = overlap * 10 - extra
                if (score > bestScore) {
                    bestScore = score
                    best = candidate
                }
            }
            if (best != null) return best
        }
        return matches[0]
    }

    private fun editionTags(edition: String): Set<String> =
        if (edition.isEmpty()) emptySet() else edition.split('|').filter { it.isNotEmpty() }.toSet()

    @JvmStatic
    fun resolveProgress(
        history: History?,
        source: Vod?,
        flag: Flag?,
        episode: Episode?,
        playSeason: Int?,
        playNumber: Int?,
        originalEpisodeSelection: Boolean,
        manualPlayback: Boolean
    ): History? {
        if (history == null || source == null || episode == null) return null
        val sameSource = source.siteKey == history.siteKey && source.id == history.vodId

        if (playSeason != null || playNumber != null) {
            if (history.mediaSeason != null && history.mediaEpisode != null) {
                if (history.mediaSeason != playSeason || history.mediaEpisode != playNumber) return null
            } else if (!matchesCoordinate(history, playSeason, playNumber)) {
                return null
            }
        } else if (!originalEpisodeSelection && (history.mediaSeason != null || history.mediaEpisode != null)) {
            return null
        }

        if (originalEpisodeSelection) {
            if (sameSource) {
                if (flag != null && matchesFlagAndEpisode(history, source, flag, episode)) return history
                if (flag != null && !manualPlayback && matchesEpisodeInFlag(history, source, flag, episode)) return history
                return null
            }
            if (manualPlayback) return null
            return if (matchesCrossSiteEpisode(history, source, episode)) history else null
        }

        if (playSeason == null && playNumber == null && sameSource && flag != null && hasMultipleDistinctFiles(source)) {
            if (matchesFlagAndEpisode(history, source, flag, episode)) return history
            if (!manualPlayback && matchesEpisodeInFlag(history, source, flag, episode)) return history
            return null
        }

        return history
    }

    @JvmStatic
    fun isValidReturnedHistory(returned: History?, expectedRef: String?): Boolean =
        returned != null && returned.canSave() && !expectedRef.isNullOrEmpty() && expectedRef == returned.mediaRef

    @JvmStatic
    fun acceptReturnedHistory(
        current: History?,
        returned: History?,
        expectedRef: String?,
        stored: History?
    ): History? {
        if (isValidReturnedHistory(returned, expectedRef)) return returned
        return stored ?: current
    }

    @JvmStatic
    fun sameHistorySnapshot(a: History?, b: History?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        return a.key == b.key
            && a.mediaRef == b.mediaRef
            && a.mediaSeason == b.mediaSeason
            && a.mediaEpisode == b.mediaEpisode
            && a.vodFlag == b.vodFlag
            && a.vodRemarks == b.vodRemarks
            && a.episodeUrl == b.episodeUrl
            && a.position == b.position
            && a.duration == b.duration
            && a.createTime == b.createTime
    }

    @JvmStatic
    fun canAdoptSourceHistory(matched: History?, expectedRef: String?): Boolean =
        matched != null && (matched.mediaRef.isEmpty() || (!expectedRef.isNullOrEmpty() && expectedRef == matched.mediaRef))

    @JvmStatic
    fun findMatchingWorkHistory(
        work: Vod?,
        cid: Int,
        byMedia: History?,
        candidates: List<History>
    ): History? {
        if (byMedia != null) return byMedia
        if (work == null || candidates.isEmpty()) return null
        val sources = ArrayList<Vod>()
        if (work.siteKey.isNotEmpty() && work.id.isNotEmpty()) sources.add(work)
        for (candidate in work.sourceCandidates) {
            if (candidate != null && candidate.siteKey.isNotEmpty() && candidate.id.isNotEmpty()) {
                sources.add(candidate)
            }
        }
        var best: History? = null
        for (source in sources) {
            val targetKey = LanHistoryMapper.localKey("${source.siteKey}${AppDatabase.SYMBOL}${source.id}", cid)
            val matched = History.findCanonicalMatch(targetKey, candidates) ?: continue
            if (best == null || matched.createTime > best.createTime) {
                best = matched
            }
        }
        return best
    }

    @JvmStatic
    fun updateLibraryPlaybackCoordinates(history: History?, item: Episode?, hasLaunchEpisode: Boolean) {
        if (history == null || item == null || !hasLaunchEpisode) return
        if (item.isGeneratedLabel || item.number <= 0) return
        val label = item.label
        if (!label.isApiSafe || label.isVariety) return
        val currentSeason = history.mediaSeason
        if (label.isSpecial && currentSeason != 0) return
        val resolvedSeason = label.season() ?: currentSeason ?: return
        history.mediaSeason = resolvedSeason
        history.mediaEpisode = item.number
    }

    private fun extractTrailingSeason(name: String): Int? {
        val raw = name.replace('\u3000', ' ').trim()
        if (raw.isEmpty()) return null
        val text = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace('\u3000', ' ').trim()
        if (text.isEmpty()) return null
        val parsed = EpisodeLabelParser.parse(text)
        if (parsed.part().isNotEmpty() || parsed.number() != null) return null
        if (NON_SEASON_QUALIFIER_SUFFIX.containsMatchIn(text) || NON_SEASON_QUALIFIER_SUFFIX.containsMatchIn(raw)) return null
        SEASON_WORD_ROMAN.find(text)?.let { match ->
            return parseRoman(match.groupValues[1])
        }
        TRAILING_UNICODE_ROMAN.find(raw)?.let { match ->
            val ch = match.groupValues[1][0]
            return (ch - 'Ⅰ') + 1
        }
        TRAILING_SEASON_NUMBER.find(text)?.let { match ->
            return match.groupValues[1].toIntOrNull()
        }
        TRAILING_SEASON_ROMAN.find(text)?.let { match ->
            return parseRoman(match.groupValues[1])
        }
        return null
    }

    private fun parseRoman(value: String): Int? {
        val text = value.uppercase(Locale.ROOT)
        var total = 0
        var previous = 0
        for (i in text.length - 1 downTo 0) {
            val current = when (text[i]) {
                'I' -> 1
                'V' -> 5
                'X' -> 10
                else -> return null
            }
            total += if (current < previous) -current else current
            previous = current
        }
        return total.takeIf { it > 0 }
    }

    private fun historyMatchesTarget(
        history: History,
        target: EpisodeTarget,
        season: Int?,
        sourceSeason: Int?
    ): Boolean {
        if (history.mediaSeason != null && history.mediaEpisode != null) {
            return history.mediaSeason == season && history.mediaEpisode == target.number
        }
        if (EpisodeTarget.of(history.episode, target.season).sameSelection(target)) return true
        val savedTarget = EpisodeTarget.of(history.episode, resolveSeason(history) ?: sourceSeason)
        if (savedTarget.sameSelection(target)) return true
        if (target.number != null) {
            return matchesCoordinate(history, target.season ?: season, target.number)
        }
        return !history.isEpisodeLabelGenerated
            && history.vodRemarks.isNotEmpty()
            && MediaMatcher.normalizedEpisodeName(history.vodRemarks) == MediaMatcher.normalizedEpisodeName(target.name)
    }

    private fun matchesCrossSiteEpisode(history: History, source: Vod, episode: Episode): Boolean {
        if (history.isEpisodeLabelGenerated || history.vodRemarks.isEmpty()) return false
        val sourceSeason = SmartSourceSelector.implicitEpisodeSeason(source)
        val target = EpisodeTarget.of(history.episode, resolveSeason(history) ?: sourceSeason)
        return target.matches(episode, sourceSeason)
    }

    private fun isHydratedMovie(source: Vod): Boolean {
        val kind = MediaMatcher.kind(source.typeName)
        if (kind != MediaIdentity.Kind.UNKNOWN) return kind == MediaIdentity.Kind.MOVIE
        return source.flags.asSequence()
            .flatMap { it.episodes.asSequence() }
            .none { !it.isGeneratedLabel && it.label.isApiSafe }
    }

    private fun hasMultipleDistinctFiles(source: Vod): Boolean {
        val urls = HashSet<String>()
        for (flag in source.flags) {
            for (ep in flag.episodes) {
                if (ep.url.isEmpty() || ep.label.isPreview) continue
                urls.add(ep.url)
                if (urls.size > 1) return true
            }
        }
        return false
    }
}
