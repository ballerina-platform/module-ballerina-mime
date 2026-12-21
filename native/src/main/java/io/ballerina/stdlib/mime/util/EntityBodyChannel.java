/*
*  Copyright (c) 2018, WSO2 Inc. (http://www.wso2.org) All Rights Reserved.
*
*  WSO2 Inc. licenses this file to you under the Apache License,
*  Version 2.0 (the "License"); you may not use this file except
*  in compliance with the License.
*  You may obtain a copy of the License at
*
*    http://www.apache.org/licenses/LICENSE-2.0
*
*  Unless required by applicable law or agreed to in writing,
*  software distributed under the License is distributed on an
*  "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
*  KIND, either express or implied.  See the License for the
*  specific language governing permissions and limitations
*  under the License.
*/

package io.ballerina.stdlib.mime.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.spi.AbstractInterruptibleChannel;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Represent entity body as a byte channel.
 * <p>
 * Reads the input stream the way the JDK's {@code Channels.newChannel} does, but serializes reads with a lock instead
 * of a monitor. The JDK's channel holds a monitor while it reads, and when the stream blocks, as a network body does
 * while it waits for the next content, a virtual thread parked in that monitor keeps its carrier on JDK 21, so
 * concurrent reads stall each other.
 *
 * @since 0.963.0
 */
public class EntityBodyChannel extends AbstractInterruptibleChannel implements ByteChannel {
    private static final int TRANSFER_SIZE = 8192;

    private final InputStream inputStream;
    private final ReentrantLock readLock = new ReentrantLock();
    private byte[] buffer = new byte[0];

    public EntityBodyChannel(InputStream inputStream) {
        this.inputStream = inputStream;
    }

    // Same contract as the JDK's channel over an input stream: blocks at most once, then takes only what is available
    @Override
    public int read(ByteBuffer dst) throws IOException {
        readLock.lock();
        try {
            if (!isOpen()) {
                throw new ClosedChannelException();
            }
            if (dst.isReadOnly()) {
                throw new IllegalArgumentException("Read-only buffer");
            }
            int length = dst.remaining();
            int totalRead = 0;
            int bytesRead = 0;
            while (totalRead < length) {
                int bytesToRead = Math.min(length - totalRead, TRANSFER_SIZE);
                if (buffer.length < bytesToRead) {
                    buffer = new byte[bytesToRead];
                }
                if (totalRead > 0 && inputStream.available() <= 0) {
                    break;
                }
                try {
                    begin();
                    bytesRead = inputStream.read(buffer, 0, bytesToRead);
                } finally {
                    end(bytesRead > 0);
                }
                if (bytesRead < 0) {
                    break;
                }
                totalRead += bytesRead;
                dst.put(buffer, 0, bytesRead);
            }
            return bytesRead < 0 && totalRead == 0 ? -1 : totalRead;
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
        return 0;
    }

    @Override
    protected void implCloseChannel() throws IOException {
        inputStream.close();
    }
}
