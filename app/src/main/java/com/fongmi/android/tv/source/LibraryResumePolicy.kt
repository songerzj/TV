package com.fongmi.android.tv.source

import com.fongmi.android.tv.bean.Episode
import com.fongmi.android.tv.bean.Flag
import com.fongmi.android.tv.bean.History
import com.fongmi.android.tv.bean.Vod

/**
 * Pure-JVM matching and progress-preservation policy for resuming TV library history,
 * including records synced from mobile or LAN/WebDAV (where episodeUrl is cleared and
 * TMDB mediaSeason/mediaEpisode coordinates may be absent) and cloud-drive sources that
 * rotate signed playback URLs on refresh.
 */
object LibraryResumePolicy {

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
        if (history.mediaSeason != null || history.mediaEpisode != null) {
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
        val savedName = history.vodRemarks
        if (savedName.isEmpty()) return false
        if (episode.name.equals(savedName, ignoreCase = true)) {
            val matchingUrls = flag.episodes
                .filter { it.name.equals(savedName, ignoreCase = true) && it.url.isNotEmpty() }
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

    @JvmStatic
    fun selectSavedEpisode(
        source: Vod?,
        history: History?,
        movie: Boolean,
        target: EpisodeTarget?,
        season: Int?
    ): SmartSourceSelector.FlagSelection? {
        if (source == null || history == null || source.flags.isEmpty()) return null
        val flagName = history.vodFlag.orEmpty()
        val sourceSeason = SmartSourceSelector.implicitEpisodeSeason(source)

        if (!movie && target != null) {
            if (!historyMatchesTarget(history, target, season, sourceSeason)) return null
            if (history.episodeUrl.isNotEmpty()) {
                val byUrl = SmartSourceSelector.selectExplicitEpisode(source, history.episodeUrl, flagName)
                if (byUrl != null && target.matches(byUrl.episode(), sourceSeason)) return byUrl
            }
            if (history.vodRemarks.isNotEmpty() && flagName.isNotEmpty()) {
                val byLabel = SmartSourceSelector.selectLibraryEpisode(source, history.episodeUrl, history.vodRemarks, flagName)
                if (byLabel != null && (target.matches(byLabel.episode(), sourceSeason)
                            || (history.episodeUrl.isEmpty() && history.isEpisodeLabelGenerated && !byLabel.episode().label.isPreview))
                ) {
                    return byLabel
                }
            }
            return null
        }

        // Movie selection, or unhydrated non-TMDB resume where movie() defaulted to true before detail loaded.
        val hydratedMovie = isHydratedMovie(source)
        if (history.episodeUrl.isNotEmpty()) {
            val byUrl = SmartSourceSelector.selectExplicitEpisode(source, history.episodeUrl, flagName)
            if (byUrl != null && (!hydratedMovie || !byUrl.episode().label.isPreview)) return byUrl
        }
        if (history.vodRemarks.isNotEmpty() && flagName.isNotEmpty()) {
            val byLabel = SmartSourceSelector.selectLibraryEpisode(source, history.episodeUrl, history.vodRemarks, flagName)
            if (byLabel != null && (!hydratedMovie || !byLabel.episode().label.isPreview)) return byLabel
        }
        if (history.vodRemarks.isNotEmpty() && !history.isEpisodeLabelGenerated) {
            val fallbackTarget = EpisodeTarget.of(history.episode, resolveSeason(history) ?: sourceSeason)
            val flags = ArrayList(source.flags)
            flags.sortWith(Comparator.comparingInt { if (it.flag == flagName) 0 else 1 })
            for (flag in flags) {
                val episode = SmartSourceSelector.findEpisode(flag, fallbackTarget, sourceSeason)
                if (episode != null && (!hydratedMovie || !episode.label.isPreview)) {
                    return SmartSourceSelector.FlagSelection(flag, episode, 0, flag.episodes.size)
                }
            }
        }
        return null
    }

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

        if (history.mediaSeason != null || history.mediaEpisode != null) {
            if (history.mediaSeason != playSeason || history.mediaEpisode != playNumber) return null
        } else if (playSeason != null || playNumber != null) {
            if (!matchesCoordinate(history, playSeason, playNumber)) return null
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

    private fun historyMatchesTarget(
        history: History,
        target: EpisodeTarget,
        season: Int?,
        sourceSeason: Int?
    ): Boolean {
        if (history.mediaSeason != null || history.mediaEpisode != null) {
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
