/*
 * Copyright 2026 DVARA Labs, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dvarahq.server.v1;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class AudioFilesTest {

    /** A WAV file: 16 kHz, mono, 16-bit, so 32,000 bytes a second, with {@code dataBytes} of samples. */
    static byte[] wav(int dataBytes) {
        ByteBuffer b = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + dataBytes)
                .put("WAVE".getBytes(StandardCharsets.US_ASCII))
                .put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(16_000).putInt(32_000)
                .putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(dataBytes);
        return b.array();
    }

    /** A constant-rate MP3: MPEG-1 Layer III, 128 kbit/s, 44.1 kHz, so 16,000 bytes a second. */
    static byte[] mp3(int bytes) {
        byte[] b = new byte[bytes];
        b[0] = (byte) 0xFF;
        b[1] = (byte) 0xFB;
        b[2] = (byte) 0x90;
        b[3] = (byte) 0x64;
        return b;
    }

    private static byte[] startingWith(String ascii, int length) {
        byte[] b = new byte[length];
        byte[] head = ascii.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(head, 0, b, 0, head.length);
        return b;
    }

    @Test
    void eachAudioFormatIsKnownByItsBytes() {
        assertThat(AudioFiles.mediaType(wav(10))).isEqualTo("audio/wav");
        assertThat(AudioFiles.mediaType(mp3(100))).isEqualTo("audio/mpeg");
        assertThat(AudioFiles.mediaType(startingWith("ID3", 20))).isEqualTo("audio/mpeg");
        assertThat(AudioFiles.mediaType(startingWith("\0\0\0 ftypM4A ", 20))).isEqualTo("audio/mp4");
        assertThat(AudioFiles.mediaType(new byte[] {0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 0})).isEqualTo("audio/webm");
        assertThat(AudioFiles.mediaType(startingWith("OggS", 20))).isEqualTo("audio/ogg");
        assertThat(AudioFiles.mediaType(startingWith("fLaC", 20))).isEqualTo("audio/flac");
    }

    @Test
    void anythingElseIsNotAudio_whateverItIsNamed() {
        assertThat(AudioFiles.mediaType("hello, this is a text file".getBytes(StandardCharsets.UTF_8))).isNull();
        assertThat(AudioFiles.mediaType(new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10})).isNull();
        assertThat(AudioFiles.mediaType(startingWith("%PDF-1.7", 20))).isNull();
        assertThat(AudioFiles.mediaType(startingWith("RIFF\0\0\0\0WEBP", 20))).as("a WebP image is RIFF too").isNull();
        // Frame sync, but Layer I: not an MP3.
        assertThat(AudioFiles.mediaType(new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0x90, 0x64})).isNull();
        assertThat(AudioFiles.mediaType(new byte[0])).isNull();
        assertThat(AudioFiles.mediaType(null)).isNull();
    }

    @Test
    void aWavFilesLengthIsReadFromItsHeader() {
        assertThat(AudioFiles.durationSeconds(wav(64_000), "audio/wav")).isEqualByComparingTo("2.000");
        assertThat(AudioFiles.durationSeconds(wav(8_000), "audio/wav")).isEqualByComparingTo("0.250");
    }

    @Test
    void aConstantRateMp3sLengthComesFromItsBitRate() {
        assertThat(AudioFiles.durationSeconds(mp3(48_000), "audio/mpeg")).isEqualByComparingTo("3.000");
    }

    @Test
    void anMp3WithAnId3TagIsMeasuredFromItsFirstFrame() {
        byte[] frames = mp3(16_000);
        byte[] tagged = new byte[10 + 100 + frames.length];
        System.arraycopy("ID3".getBytes(StandardCharsets.US_ASCII), 0, tagged, 0, 3);
        tagged[9] = 100;
        System.arraycopy(frames, 0, tagged, 110, frames.length);
        assertThat(AudioFiles.durationSeconds(tagged, "audio/mpeg")).isEqualByComparingTo("1.000");
    }

    @Test
    void aVariableRateMp3sLengthComesFromItsXingFrameCount() {
        byte[] b = mp3(4_000);
        int xing = 4 + 32;
        System.arraycopy("Xing".getBytes(StandardCharsets.US_ASCII), 0, b, xing, 4);
        b[xing + 7] = 1;      // flags: frame count present
        b[xing + 11] = 100;   // 100 frames of 1,152 samples at 44.1 kHz
        assertThat(AudioFiles.durationSeconds(b, "audio/mpeg")).isEqualByComparingTo("2.612");
    }

    @Test
    void otherFormatsAreNotMeasured() {
        assertThat(AudioFiles.durationSeconds(startingWith("OggS", 100), "audio/ogg")).isNull();
        assertThat(AudioFiles.durationSeconds(startingWith("fLaC", 100), "audio/flac")).isNull();
    }
}
