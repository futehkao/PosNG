package com.futeh.progeny.iso;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Reproduces the NPE race condition in BaseChannel.disconnect()
 * where the socket field is read multiple times without synchronization.
 *
 * Production scenario:
 *   Thread A (HeartBeatRunnable) and Thread B (shutdown) both call disconnect()
 *   on the same BaseChannel. Thread B nulls the socket field while Thread A
 *   is between the null-check and socket.close() → NPE at BaseChannel.java:653
 *
 * BEFORE fix: test FAILS  — NPE reproduced
 * AFTER fix:  test PASSES — local variable capture prevents NPE
 */
class BaseChannelDisconnectRaceTest {

    /**
     * Minimal concrete subclass — BaseChannel is abstract but has no abstract methods
     */
    static class TestChannel extends BaseChannel {
        TestChannel() {
            super();
        }
    }

    @Test
    void testDisconnectRace_socketNulledBetweenCheckAndClose() throws Exception {

        // ── Step 1: Set up a TCP connection ──
        ServerSocket serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();

        CompletableFuture<Socket> serverSide = CompletableFuture.supplyAsync(() -> {
            try { return serverSocket.accept(); }
            catch (Exception e) { throw new RuntimeException(e); }
        });

        TestChannel channel = new TestChannel();
        channel.setHost("localhost");
        channel.setPort(port);
        channel.setPackager(new ISOBasePackager(){});  // minimal packager
        channel.connect();

        assertTrue(channel.isConnected(), "Channel must be connected");
        serverSide.get(5, TimeUnit.SECONDS);
        serverSocket.close();

        // ── Step 2: Get the private socket field ──
        Field socketField = BaseChannel.class.getDeclaredField("socket");
        socketField.setAccessible(true);

        Socket realSocket = (Socket) socketField.get(channel);
        assertNotNull(realSocket, "Real socket must exist");

        // ── Step 3: Latches for precise thread interleaving ──
        //
        // The race we're reproducing:
        //
        //   Thread A (disconnect #1):       Thread B (disconnect #2):

        //
        CountDownLatch threadA_insideSoLinger = new CountDownLatch(1);
        CountDownLatch threadB_nulledSocket   = new CountDownLatch(1);

        AtomicBoolean npeOccurred  = new AtomicBoolean(false);
        AtomicBoolean fired = new AtomicBoolean(false);

        // ── Step 4: Install torpedo socket ──
        // Intercepts setSoLinger() to pause Thread A at the exact right moment
        Socket issueSocket = new Socket() {
            @Override
            public void setSoLinger(boolean on, int linger) throws java.net.SocketException {
                // Thread A is now PAST the null check, inside setSoLinger
                // Signal Thread B to null the socket field
                threadA_insideSoLinger.countDown();

                // PAUSE — wait for Thread B to null the field
                try {
                    assertTrue(
                            threadB_nulledSocket.await(3, TimeUnit.SECONDS),
                            "Thread B should have nulled socket within 3 seconds"
                    );
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                fired.set(true);
                // Thread A now continues to socket.close()
                // If fix is NOT applied: socket field is null → NPE
                // If fix IS applied: local variable still points to this object → no NPE
            }

            @Override
            public void close() throws IOException {
                // If we reach here, Thread A used a local variable (fix is working)
                realSocket.close();
            }

            @Override public boolean isConnected() { return true; }
            @Override public boolean isClosed()    { return false; }
        };

        socketField.set(channel, issueSocket);

        //  Step 5: Thread B — simulates the competing disconnect() 
        // Waits for Thread A to be inside setSoLinger, then nulls the socket field
        Thread threadB = new Thread(() -> {
            try {
                threadA_insideSoLinger.await(3, TimeUnit.SECONDS);

                // This is what the competing disconnect() does at its end:
                // socket = null
                socketField.set(channel, null);

                // Also null serverIn/serverOut (competing disconnect cleans these too)
                Field serverInField = BaseChannel.class.getDeclaredField("serverIn");
                serverInField.setAccessible(true);
                serverInField.set(channel, null);

                Field serverOutField = BaseChannel.class.getDeclaredField("serverOut");
                serverOutField.setAccessible(true);
                serverOutField.set(channel, null);

                // Signal Thread A to continue
                threadB_nulledSocket.countDown();

            } catch (Exception e) {
                threadB_nulledSocket.countDown(); // unblock Thread A regardless
            }
        }, "Thread-B-Shutdown");

        // ── Step 6: Thread A — calls disconnect() (will hit the torpedo) ──
        Thread threadA = new Thread(() -> {
            try {
                channel.disconnect();
            } catch (NullPointerException e) {
                npeOccurred.set(true);
            } catch (Exception e) {
                if (e.getCause() instanceof NullPointerException) {
                    npeOccurred.set(true);
                }
                // IOException, SocketException etc — not the bug
            }
        }, "Thread-A-HeartBeat");

        // ── Step 7: Run the race ──
        threadB.start();
        threadA.start();

        threadA.join(5_000);
        threadB.join(5_000);

        // ── Step 8: Assert ──
        assertTrue(fired.get(),
                "never fired — Thread A never reached setSoLinger(). " +
                        "Check that disconnect() calls setSoLinger before close().");

        // BEFORE fix: FAILS — socket field re-read after null-check → NPE
        // AFTER fix:  PASSES — local variable captured once, close() uses local ref
        assertFalse(npeOccurred.get(),
                "NPE in BaseChannel.disconnect() — socket field read multiple times. " +
                        "Production: HeartBeatRunnable (Thread-75) vs shutdown (Thread-42) " +
                        "racing on MC_MPMS_NZD BaseChannel (localhost:3115). " +
                        "Fix: capture socket in local variable before null-check.");
    }
}