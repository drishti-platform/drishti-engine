/*
 * Drishti Engine · engines by contract, proven with a JDK only.
 *
 * Copyright (c) 2026 Ashutosh Sinha <ajsinha@gmail.com>.
 * All rights reserved.
 *
 * PROPRIETARY AND CONFIDENTIAL.
 *
 * This file is the confidential and proprietary property of Ashutosh Sinha.
 * Unauthorised copying, use, modification, distribution or disclosure of this
 * file, via any medium, is strictly prohibited except with the express prior
 * written permission of the copyright holder.
 *
 * See the LICENSE file in the root of this repository for the full terms.
 */
package com.ash.engine.host.process;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * The worker wire (version {@link Channel#WIRE}): frames on the worker's standard input and output, big-endian, the same on both sides
 * ({@code channel.py} for Python, {@link JavaWorker} for Java). A frame is: type (1 byte), call id (8), deadline in epoch milliseconds
 * (8, 0: none), op length (2) and op (UTF-8), body length (4) and body. Standard error is the worker's log, never the channel.
 *
 * <table>
 *   <caption>Frame types</caption>
 *   <tr><td>1 READY</td><td>worker to host, once: op {@code wire=1;pid=..;runtime=..}</td></tr>
 *   <tr><td>2 CALL</td><td>host to worker: op, body, the call's deadline (the worker ends itself well past it)</td></tr>
 *   <tr><td>3 RESULT</td><td>worker to host: the call's body</td></tr>
 *   <tr><td>4 ERROR</td><td>worker to host: op is the code ({@code ENG-nnnn} or the engine's), body the words</td></tr>
 *   <tr><td>5 CANCEL</td><td>host to worker: stop that call (a fork child is killed; a warm call is interrupted)</td></tr>
 *   <tr><td>6 PROGRESS</td><td>worker to host: op the words, body the fraction as text</td></tr>
 *   <tr><td>7 SHUTDOWN</td><td>host to worker: end when idle</td></tr>
 *   <tr><td>8 STARTED</td><td>worker to host: a fork child runs the call (body: its pid as text)</td></tr>
 * </table>
 */
final class Frames {

    static final int READY = 1;
    static final int CALL = 2;
    static final int RESULT = 3;
    static final int ERROR = 4;
    static final int CANCEL = 5;
    static final int PROGRESS = 6;
    static final int SHUTDOWN = 7;
    static final int STARTED = 8;

    /** The largest body either side accepts (a larger answer goes through a frame file under the work folder). */
    static final int MAX_BODY = 1 << 30;

    /** One frame. */
    record Frame(int type, long id, long deadline, String op, byte[] body) {

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private Frames() {
    }

    /** Writes one frame; the caller holds the stream's lock and flushes. */
    static void write(DataOutputStream out, int type, long id, long deadline, String op, byte[] body) throws IOException {
        byte[] o = op == null ? new byte[0] : op.getBytes(StandardCharsets.UTF_8);
        byte[] b = body == null ? new byte[0] : body;
        if (o.length > 0xFFFF || b.length > MAX_BODY) {
            throw new IOException("a frame too large: op " + o.length + " bytes, body " + b.length + " bytes");
        }
        out.writeByte(type);
        out.writeLong(id);
        out.writeLong(deadline);
        out.writeShort(o.length);
        out.write(o);
        out.writeInt(b.length);
        out.write(b);
    }

    /** Reads one frame; null at the end of the stream between frames; an {@link IOException} for a broken one. */
    static Frame read(DataInputStream in) throws IOException {
        int type = in.read();
        if (type < 0) {
            return null;
        }
        if (type < READY || type > STARTED) {
            throw new IOException("a frame of unknown type " + type + ": the channel is broken");
        }
        long id = in.readLong();
        long deadline = in.readLong();
        int ol = in.readUnsignedShort();
        byte[] o = in.readNBytes(ol);
        int bl = in.readInt();
        if (o.length != ol || bl < 0 || bl > MAX_BODY) {
            throw new EOFException("a broken frame (op " + ol + ", body " + bl + " bytes)");
        }
        byte[] b = in.readNBytes(bl);
        if (b.length != bl) {
            throw new EOFException("a frame cut short (" + b.length + " of " + bl + " bytes)");
        }
        return new Frame(type, id, deadline, new String(o, StandardCharsets.UTF_8), b);
    }
}
