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

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * What an uploaded audio file is, judged by its bytes, and how long it plays where its header says. The file name
 * and the media type the caller sent are not trusted: a file is audio only when its first bytes say so.
 *
 * <p>Length is read from a WAV file's header, and from an MP3 file's frames: its Xing or Info header where it has
 * one, and otherwise its first frame's bit rate. Other formats return no length, and a call whose provider reports
 * none either is metered with no audio seconds, so it is left unpriced rather than priced at zero.
 */
final class AudioFiles {

    private AudioFiles() {
    }

    /** The media type the bytes are, or null when they are not one of the audio formats taken. */
    static String mediaType(byte[] b) {
        if (b == null || b.length < 4) {
            return null;
        }
        if (b.length >= 12 && ascii(b, 0, "RIFF") && ascii(b, 8, "WAVE")) {
            return "audio/wav";
        }
        if (ascii(b, 0, "ID3") || mp3FrameAt(b, 0)) {
            return "audio/mpeg";
        }
        if (b.length >= 8 && ascii(b, 4, "ftyp")) {
            return "audio/mp4";
        }
        if ((b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) {
            return "audio/webm";
        }
        if (ascii(b, 0, "OggS")) {
            return "audio/ogg";
        }
        if (ascii(b, 0, "fLaC")) {
            return "audio/flac";
        }
        return null;
    }

    /** How long the audio plays, in seconds to three places, or null when its header does not say. */
    static BigDecimal durationSeconds(byte[] b, String mediaType) {
        if ("audio/wav".equals(mediaType)) {
            return wavSeconds(b);
        }
        if ("audio/mpeg".equals(mediaType)) {
            return mp3Seconds(b);
        }
        return null;
    }

    // ---------------------------------------------------------------- WAV

    private static BigDecimal wavSeconds(byte[] b) {
        long byteRate = 0;
        int i = 12;
        while (i + 8 <= b.length) {
            long size = le32(b, i + 4);
            if (ascii(b, i, "fmt ") && i + 20 <= b.length) {
                byteRate = le32(b, i + 16);
            } else if (ascii(b, i, "data")) {
                if (byteRate <= 0) {
                    return null;
                }
                // A streamed WAV may give its data size as 0 or all ones; then the file's length is what is left.
                long data = size == 0 || size == 0xFFFFFFFFL || i + 8 + size > b.length ? b.length - (i + 8) : size;
                return seconds(data, byteRate);
            }
            i += 8 + (int) Math.min(size + (size & 1), Integer.MAX_VALUE - 16);
        }
        return null;
    }

    // ---------------------------------------------------------------- MP3

    private static final int[] BITRATE_V1_L3 = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320};
    private static final int[] BITRATE_V2_L3 = {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160};
    private static final int[][] SAMPLE_RATES = {
            {11025, 12000, 8000},   // MPEG 2.5
            null,                   // reserved
            {22050, 24000, 16000},  // MPEG 2
            {44100, 48000, 32000},  // MPEG 1
    };

    private static BigDecimal mp3Seconds(byte[] b) {
        int start = 0;
        if (ascii(b, 0, "ID3") && b.length >= 10) {
            // The tag's size is four 7-bit bytes, and a footer adds ten more.
            int size = ((b[6] & 0x7F) << 21) | ((b[7] & 0x7F) << 14) | ((b[8] & 0x7F) << 7) | (b[9] & 0x7F);
            start = 10 + size + ((b[5] & 0x10) != 0 ? 10 : 0);
        }
        int limit = Math.min(b.length - 4, start + 64 * 1024);
        while (start < limit && !mp3FrameAt(b, start)) {
            start++;
        }
        if (!mp3FrameAt(b, start)) {
            return null;
        }
        int version = (b[start + 1] >> 3) & 0x03;
        int bitrateIndex = (b[start + 2] >> 4) & 0x0F;
        int rateIndex = (b[start + 2] >> 2) & 0x03;
        boolean mono = ((b[start + 3] >> 6) & 0x03) == 3;
        int sampleRate = SAMPLE_RATES[version][rateIndex];
        boolean v1 = version == 3;
        int samplesPerFrame = v1 ? 1152 : 576;

        // A VBR file says how many frames it has, in a Xing or Info header after the first frame's side data.
        int xing = start + 4 + (v1 ? (mono ? 17 : 32) : (mono ? 9 : 17));
        if (xing + 12 <= b.length && (ascii(b, xing, "Xing") || ascii(b, xing, "Info"))
                && (be32(b, xing + 4) & 0x1) != 0) {
            long frames = be32(b, xing + 8);
            if (frames > 0) {
                return BigDecimal.valueOf(frames * samplesPerFrame)
                        .divide(BigDecimal.valueOf(sampleRate), 3, RoundingMode.HALF_UP);
            }
        }
        // Otherwise the file is taken as constant bit rate: its length over the first frame's rate.
        int kbps = (v1 ? BITRATE_V1_L3 : BITRATE_V2_L3)[bitrateIndex];
        if (kbps == 0) {
            return null;
        }
        return seconds(b.length - start, kbps * 1000L / 8);
    }

    /** A Layer III frame header at {@code i}: frame sync, a known version, a usable bit rate and sample rate. */
    private static boolean mp3FrameAt(byte[] b, int i) {
        if (i < 0 || i + 4 > b.length) {
            return false;
        }
        if ((b[i] & 0xFF) != 0xFF || (b[i + 1] & 0xE0) != 0xE0) {
            return false;
        }
        int version = (b[i + 1] >> 3) & 0x03;
        int layer = (b[i + 1] >> 1) & 0x03;
        int bitrateIndex = (b[i + 2] >> 4) & 0x0F;
        int rateIndex = (b[i + 2] >> 2) & 0x03;
        return version != 1 && layer == 1 && bitrateIndex != 0x0F && rateIndex != 3;
    }

    // ---------------------------------------------------------------- bytes

    private static BigDecimal seconds(long bytes, long bytesPerSecond) {
        if (bytes <= 0 || bytesPerSecond <= 0) {
            return null;
        }
        return BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(bytesPerSecond), 3, RoundingMode.HALF_UP);
    }

    private static boolean ascii(byte[] b, int at, String s) {
        if (at + s.length() > b.length) {
            return false;
        }
        for (int k = 0; k < s.length(); k++) {
            if (b[at + k] != (byte) s.charAt(k)) {
                return false;
            }
        }
        return true;
    }

    private static long le32(byte[] b, int i) {
        return (b[i] & 0xFFL) | (b[i + 1] & 0xFFL) << 8 | (b[i + 2] & 0xFFL) << 16 | (b[i + 3] & 0xFFL) << 24;
    }

    private static long be32(byte[] b, int i) {
        return (b[i] & 0xFFL) << 24 | (b[i + 1] & 0xFFL) << 16 | (b[i + 2] & 0xFFL) << 8 | (b[i + 3] & 0xFFL);
    }
}
