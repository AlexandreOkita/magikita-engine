// SPDX-License-Identifier: GPL-3.0-or-later
package rl.play;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Random;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

class Crc32Test {
    /** The key of an ability is this sum: with another one, keys made with the class of Java would no longer match. */
    @Test void theBotsOwnChecksumIsJavas() {
        var random = new Random(1);
        for (int size = 0; size < 500; size++) {
            var bytes = new byte[size];
            random.nextBytes(bytes);
            var java = new CRC32();
            java.update(bytes);
            assertEquals(java.getValue(), ObsEncoder.crc32(bytes), size + " bytes");
        }
    }
}
