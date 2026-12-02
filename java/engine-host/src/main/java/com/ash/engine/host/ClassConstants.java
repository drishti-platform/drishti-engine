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
package com.ash.engine.host;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

/**
 * The string constants of a class file, read as bytes (JVM specification 4.4): what discovery needs to match a registered engine class to
 * its descriptor without loading the class. Reads the constant pool only; runs nothing.
 */
final class ClassConstants {

    private ClassConstants() {
    }

    /** The values of the class's {@code CONSTANT_String} entries (its string literals and constant fields); empty when it is not a class file. */
    static Set<String> strings(byte[] classFile) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(classFile));
        if (classFile.length < 10 || in.readInt() != 0xCAFEBABE) {
            return Set.of();
        }
        in.readUnsignedShort();                                            // minor
        in.readUnsignedShort();                                            // major
        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        int[] stringRefs = new int[count];
        int refs = 0;
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> utf8[i] = in.readUTF();                          // Utf8: u2 length + modified UTF-8, as readUTF reads it
                case 8 -> stringRefs[refs++] = in.readUnsignedShort();     // String -> Utf8
                case 7, 16, 19, 20 -> in.skipNBytes(2);                    // Class, MethodType, Module, Package
                case 15 -> in.skipNBytes(3);                               // MethodHandle
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);      // Integer, Float, the refs, NameAndType, (Invoke)Dynamic
                case 5, 6 -> {                                             // Long, Double: two entries
                    in.skipNBytes(8);
                    i++;
                }
                default -> throw new IOException("constant pool tag " + tag + " at " + i + " is not one of the class file format");
            }
        }
        Set<String> out = new HashSet<>();
        for (int k = 0; k < refs; k++) {
            int at = stringRefs[k];
            if (at > 0 && at < count && utf8[at] != null) {
                out.add(utf8[at]);
            }
        }
        return out;
    }
}
