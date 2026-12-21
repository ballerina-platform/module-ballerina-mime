/*
 * Copyright (c) 2026, WSO2 Inc. (http://www.wso2.org) All Rights Reserved.
 *
 * WSO2 Inc. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.stdlib.mime.util;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

/**
 * Tests for {@link EntityBodyChannel}.
 */
public class EntityBodyChannelTest {

    private static final String PINNED_EVENT = "jdk.VirtualThreadPinned";
    private static final long CONTENT_DELAY_MILLIS = 200;
    private static final long PINNED_THRESHOLD_MILLIS = 50;

    @Test(description = "A virtual thread waiting for the next content of a streamed body must not pin its carrier")
    public void testWaitingForContentDoesNotPinTheCarrier() throws Exception {
        assertEquals(countPinnedEventsWhileWaitingForContent(EntityBodyChannel::new), 0);
    }

    @Test(description = "The JDK channel over an input stream pins, so the test above can detect pinning")
    public void testWaitingThroughTheJdkChannelPinsTheCarrier() throws Exception {
        if (Runtime.version().feature() >= 24) {
            throw new SkipException("JDK 24 and later no longer pin a virtual thread blocked in a monitor");
        }
        assertTrue(countPinnedEventsWhileWaitingForContent(Channels::newChannel) > 0);
    }

    @Test(description = "Reads the whole body and then reports its end")
    public void testReadsTheBodyUntilItEnds() throws IOException {
        byte[] body = new byte[20000];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) i;
        }
        EntityBodyChannel channel = new EntityBodyChannel(new ByteArrayInputStream(body));

        ByteBuffer buffer = ByteBuffer.allocate(body.length + 10);
        int read;
        while ((read = channel.read(buffer)) >= 0) {
            assertTrue(read > 0 || !buffer.hasRemaining(), "A read returned nothing before the end of the body");
        }
        assertEquals(buffer.position(), body.length);
        assertEquals(Arrays.copyOf(buffer.array(), body.length), body);
        assertEquals(channel.read(ByteBuffer.allocate(1)), -1);
    }

    @Test(description = "Blocks at most once, then returns only what is available, as the JDK channel does")
    public void testReturnsWhatIsAvailableAfterTheFirstRead() throws IOException {
        InputStream partial = new InputStream() {
            private int remaining = 5;

            @Override
            public int read() {
                return remaining-- > 0 ? 'a' : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                int count = Math.min(len, remaining);
                for (int i = 0; i < count; i++) {
                    b[off + i] = 'a';
                }
                remaining -= count;
                return count;
            }

            @Override
            public int available() {
                return 0;
            }
        };
        EntityBodyChannel channel = new EntityBodyChannel(partial);
        ByteBuffer buffer = ByteBuffer.allocate(64);
        assertEquals(channel.read(buffer), 5);
    }

    @Test(description = "A closed channel closes its stream and rejects reads")
    public void testClosedChannelRejectsReads() throws IOException {
        AtomicBoolean streamClosed = new AtomicBoolean();
        InputStream stream = new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() {
                streamClosed.set(true);
            }
        };
        EntityBodyChannel channel = new EntityBodyChannel(stream);
        assertTrue(channel.isOpen());

        channel.close();
        assertFalse(channel.isOpen());
        assertTrue(streamClosed.get());
        expectThrows(ClosedChannelException.class, () -> channel.read(ByteBuffer.allocate(1)));
        // Closure is reported before a read-only buffer is, as the JDK channel does
        expectThrows(ClosedChannelException.class, () -> channel.read(ByteBuffer.allocate(1).asReadOnlyBuffer()));
    }

    @Test(description = "A read-only buffer is rejected before anything is read, as the JDK channel does")
    public void testReadOnlyBufferIsRejectedWithoutReading() throws IOException {
        EntityBodyChannel channel = new EntityBodyChannel(
                new ByteArrayInputStream("ab".getBytes(StandardCharsets.UTF_8)));
        expectThrows(IllegalArgumentException.class, () -> channel.read(ByteBuffer.allocate(1).asReadOnlyBuffer()));
        ByteBuffer buffer = ByteBuffer.allocate(2);
        assertEquals(channel.read(buffer), 2);
        assertEquals(new String(buffer.array(), StandardCharsets.UTF_8), "ab");
    }

    @Test(description = "An interrupted reader closes the channel and its stream, as the JDK channel does")
    public void testInterruptedReaderClosesTheChannel() throws Exception {
        AtomicBoolean streamClosed = new AtomicBoolean();
        EntityBodyChannel channel = new EntityBodyChannel(
                new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8)) {
                    @Override
                    public void close() {
                        streamClosed.set(true);
                    }
                });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread reader = Thread.ofVirtual().start(() -> {
            Thread.currentThread().interrupt();
            try {
                channel.read(ByteBuffer.allocate(16));
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        reader.join(Duration.ofSeconds(5));
        assertTrue(failure.get() instanceof ClosedByInterruptException, "Got " + failure.get());
        assertFalse(channel.isOpen());
        assertTrue(streamClosed.get());
    }

    @Test(description = "A read cut short by a concurrent close is reported as such, not as the end of the body")
    public void testCloseDuringABlockedReadIsNotTheEndOfTheBody() throws Exception {
        EntityBodyChannel channel = new EntityBodyChannel(new DelayedInputStream(new CountDownLatch(1), "data"));
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread reader = Thread.ofVirtual().start(() -> {
            try {
                outcome.set(channel.read(ByteBuffer.allocate(16)));
            } catch (Throwable e) {
                outcome.set(e);
            }
        });
        waitUntilBlocked(reader);
        channel.close();
        reader.join(Duration.ofSeconds(5));
        assertTrue(outcome.get() instanceof AsynchronousCloseException, "Got " + outcome.get());
    }

    private static void waitUntilBlocked(Thread reader) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (reader.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(reader.getState(), Thread.State.WAITING, "The reader did not block waiting for content");
    }

    private static long countPinnedEventsWhileWaitingForContent(
            Function<InputStream, ? extends ReadableByteChannel> channelFactory) throws Exception {
        Path recordingFile = Files.createTempFile("pinning", ".jfr");
        try (Recording recording = new Recording()) {
            recording.enable(PINNED_EVENT).withThreshold(Duration.ofMillis(PINNED_THRESHOLD_MILLIS))
                    .withStackTrace();
            recording.start();

            CountDownLatch contentArrived = new CountDownLatch(1);
            ReadableByteChannel channel = channelFactory.apply(new DelayedInputStream(contentArrived, "data"));
            AtomicInteger bytesRead = new AtomicInteger();
            Thread reader = Thread.ofVirtual().start(() -> {
                try {
                    bytesRead.set(channel.read(ByteBuffer.allocate(16)));
                } catch (IOException e) {
                    bytesRead.set(-2);
                }
            });
            waitUntilBlocked(reader);
            Thread.sleep(CONTENT_DELAY_MILLIS);
            contentArrived.countDown();
            reader.join(Duration.ofSeconds(10));
            assertEquals(bytesRead.get(), 4, "The reader did not get the content");

            recording.stop();
            recording.dump(recordingFile);
            List<RecordedEvent> events = RecordingFile.readAllEvents(recordingFile);
            return events.stream().filter(event -> event.getEventType().getName().equals(PINNED_EVENT)).count();
        } finally {
            Files.deleteIfExists(recordingFile);
        }
    }

    // Blocks, without holding a monitor, until its content arrives, as a network body does.
    private static final class DelayedInputStream extends InputStream {
        private final CountDownLatch contentArrived;
        private final byte[] content;
        private int position;
        private volatile boolean closed;

        private DelayedInputStream(CountDownLatch contentArrived, String content) {
            this.contentArrived = contentArrived;
            this.content = content.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) < 0 ? -1 : single[0];
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                contentArrived.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            if (closed || position >= content.length) {
                return -1;
            }
            int count = Math.min(len, content.length - position);
            System.arraycopy(content, position, b, off, count);
            position += count;
            return count;
        }

        @Override
        public int available() {
            return contentArrived.getCount() == 0 ? content.length - position : 0;
        }

        // Releases a blocked read with the end of the stream, as closing a network body can.
        @Override
        public void close() {
            closed = true;
            contentArrived.countDown();
        }
    }
}
