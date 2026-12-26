package com.fongmi.android.tv.server;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.Queue;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ServerTest {

    @Test
    public void stopDetachesSynchronouslySoImmediateStartIsNotKilledByQueuedAsyncStop() {
        Queue<Runnable> stopQueue = new ArrayDeque<>();
        Server server = new Server(stopQueue::add);
        try {
            server.start();
            assertTrue("Initial start should run NanoHTTPD", server.isRunning());

            server.stop();
            assertFalse("stop() must detach nano synchronously", server.isRunning());
            assertEquals("stop() should enqueue exactly one async target stop", 1, stopQueue.size());

            // Immediate start() before the queued async stop runs must bring up a fresh Nano instance.
            server.start();
            assertTrue("Immediate start() after stop() should be running", server.isRunning());

            // Running the delayed stop from the first instance must NOT kill the newly started instance.
            stopQueue.poll().run();
            assertTrue("Old async stop must not kill newly started server", server.isRunning());
        } finally {
            server.stop();
            while (!stopQueue.isEmpty()) {
                stopQueue.poll().run();
            }
            assertFalse(server.isRunning());
        }
    }
}
