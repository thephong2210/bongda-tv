package com.bongda.tv.proxy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Dynamic MPEG-TS audio extractor & PMT rewriter for Media3 ExoPlayer HLS playback.
 *
 * <p>Solves two critical Media3 1.4.1 constraints:
 * <ul>
 *   <li>Stripping video PID packets without updating the PMT causes
 *   {@code HlsSampleStreamWrapper.maybeFinishPrepare()} to wait indefinitely on a null
 *   video {@code SampleQueue} format.</li>
 *   <li>Hosts like {@code 88.212.15.50} reverse PIDs (Audio {@code 0x100}, Video {@code 0x101}),
 *   so PAT/PMT must be resolved dynamically by {@code stream_type}.</li>
 * </ul>
 */
public final class TsAudioRepackager {

    public static final int TS_PACKET_SIZE = 188;
    public static final int STREAM_TYPE_MP1_AUDIO = 0x03;
    public static final int STREAM_TYPE_MP2_AUDIO = 0x04;
    public static final int STREAM_TYPE_AAC_ADTS = 0x0F;
    public static final int STREAM_TYPE_AAC_LATM = 0x11;
    public static final int STREAM_TYPE_AC3 = 0x81;
    public static final int STREAM_TYPE_EAC3 = 0x87;

    private static final byte[] ID3_PRIV_OWNER =
            "com.apple.streaming.transportStreamTimestamp\0".getBytes(StandardCharsets.US_ASCII);

    public enum OutputFormat {
        AAC_PACKED,
        TS_AUDIO_ONLY
    }

    public static final class RepackagedAudio {
        public final OutputFormat format;
        public final byte[] data;
        public final int audioPid;
        public final int streamType;
        public final long pts90k;

        public RepackagedAudio(OutputFormat format, byte[] data, int audioPid, int streamType, long pts90k) {
            this.format = format;
            this.data = data;
            this.audioPid = audioPid;
            this.streamType = streamType;
            this.pts90k = pts90k;
        }
    }

    public static final class PmtInfo {
        public final int pmtPid;
        public final int programNumber;
        public final int audioPid;
        public final int audioStreamType;
        public final byte[] esDescriptors;

        public PmtInfo(int pmtPid, int programNumber, int audioPid, int audioStreamType, byte[] esDescriptors) {
            this.pmtPid = pmtPid;
            this.programNumber = programNumber;
            this.audioPid = audioPid;
            this.audioStreamType = audioStreamType;
            this.esDescriptors = esDescriptors != null ? esDescriptors : new byte[0];
        }
    }

    private TsAudioRepackager() {}

    /**
     * Converts a TS segment containing audio (with or without video) into an audio-only
     * segment safe for Media3 {@code HlsMediaSource}: either packed {@code .aac} with an
     * ID3v2.4 PRIV transportStreamTimestamp header (when {@code 0x0F} AAC-ADTS), or a
     * single-stream MPEG-TS with PAT + rewritten PMT + audio PID packets only.
     */
    public static RepackagedAudio repackageAudio(byte[] tsBytes) {
        if (tsBytes == null || tsBytes.length < TS_PACKET_SIZE) {
            return null;
        }
        int offset = findFirstSyncOffset(tsBytes);
        if (offset < 0) {
            return null;
        }

        PmtInfo pmt = inspectPatAndPmt(tsBytes, offset);
        if (pmt == null || pmt.audioPid <= 0) {
            return null;
        }

        if (pmt.audioStreamType == STREAM_TYPE_AAC_ADTS) {
            PesExtractResult extracted = extractAudioPesPayloads(tsBytes, offset, pmt.audioPid);
            if (extracted != null && extracted.payload.length >= 7 && extracted.firstPts90k >= 0L) {
                int adtsStart = findFirstAdtsSync(extracted.payload);
                if (adtsStart >= 0) {
                    int adtsLen = extracted.payload.length - adtsStart;
                    long pts = extracted.firstPts90k;
                    byte[] id3 = buildId3PrivTimestamp(pts);
                    byte[] out = new byte[id3.length + adtsLen];
                    System.arraycopy(id3, 0, out, 0, id3.length);
                    System.arraycopy(extracted.payload, adtsStart, out, id3.length, adtsLen);
                    return new RepackagedAudio(
                            OutputFormat.AAC_PACKED, out, pmt.audioPid, pmt.audioStreamType, pts);
                }
            }
        }

        byte[] cleanTs = rebuildAudioOnlyTs(tsBytes, offset, pmt);
        if (cleanTs == null || cleanTs.length == 0) {
            return null;
        }
        return new RepackagedAudio(OutputFormat.TS_AUDIO_ONLY, cleanTs, pmt.audioPid, pmt.audioStreamType, 0L);
    }

    public static PmtInfo inspectPatAndPmt(byte[] tsBytes, int startOffset) {
        List<int[]> programs = findAllProgramPmtsFromPat(tsBytes, startOffset);
        for (int[] patRes : programs) {
            PmtInfo info = parsePmtForProgram(tsBytes, startOffset, patRes[0], patRes[1]);
            if (info != null) {
                return info;
            }
        }
        return null;
    }

    private static PmtInfo parsePmtForProgram(byte[] tsBytes, int startOffset, int programNum, int pmtPid) {
        byte[] pmtSection = collectPsiSection(tsBytes, startOffset, pmtPid, 0x02);
        if (pmtSection == null || pmtSection.length < 16) {
            return null;
        }
        int sectionLength = ((pmtSection[1] & 0x0F) << 8) | (pmtSection[2] & 0xFF);
        int sectionEnd = Math.min(pmtSection.length, 3 + sectionLength) - 4;
        if (sectionEnd <= 12) {
            return null;
        }
        int programInfoLen = ((pmtSection[10] & 0x0F) << 8) | (pmtSection[11] & 0xFF);
        int pos = 12 + programInfoLen;

        int chosenPid = -1;
        int chosenType = -1;
        byte[] chosenDesc = new byte[0];

        while (pos + 5 <= sectionEnd) {
            int streamType = pmtSection[pos] & 0xFF;
            int esPid = ((pmtSection[pos + 1] & 0x1F) << 8) | (pmtSection[pos + 2] & 0xFF);
            int esInfoLen = ((pmtSection[pos + 3] & 0x0F) << 8) | (pmtSection[pos + 4] & 0xFF);
            int descStart = pos + 5;
            int nextPos = descStart + esInfoLen;
            if (nextPos > sectionEnd) {
                break;
            }
            if (isSupportedAudioStreamType(streamType)) {
                int rank = audioPreferenceRank(streamType);
                int prevRank = chosenPid > 0 ? audioPreferenceRank(chosenType) : -1;
                if (rank > prevRank) {
                    chosenPid = esPid;
                    chosenType = streamType;
                    chosenDesc = new byte[esInfoLen];
                    if (esInfoLen > 0) {
                        System.arraycopy(pmtSection, descStart, chosenDesc, 0, esInfoLen);
                    }
                }
            }
            pos = nextPos;
        }
        if (chosenPid <= 0) {
            return null;
        }
        return new PmtInfo(pmtPid, programNum, chosenPid, chosenType, chosenDesc);
    }

    private static boolean isSupportedAudioStreamType(int st) {
        return st == STREAM_TYPE_AAC_ADTS
                || st == STREAM_TYPE_AAC_LATM
                || st == STREAM_TYPE_MP1_AUDIO
                || st == STREAM_TYPE_MP2_AUDIO
                || st == STREAM_TYPE_AC3
                || st == STREAM_TYPE_EAC3;
    }

    private static int audioPreferenceRank(int st) {
        if (st == STREAM_TYPE_AAC_ADTS) return 6;
        if (st == STREAM_TYPE_AAC_LATM) return 5;
        if (st == STREAM_TYPE_MP2_AUDIO) return 4;
        if (st == STREAM_TYPE_MP1_AUDIO) return 3;
        if (st == STREAM_TYPE_EAC3) return 2;
        if (st == STREAM_TYPE_AC3) return 1;
        return 0;
    }

    private static List<int[]> findAllProgramPmtsFromPat(byte[] tsBytes, int startOffset) {
        byte[] pat = collectPsiSection(tsBytes, startOffset, 0x0000, 0x00);
        if (pat == null || pat.length < 12) {
            return Collections.emptyList();
        }
        int sectionLength = ((pat[1] & 0x0F) << 8) | (pat[2] & 0xFF);
        int sectionEnd = Math.min(pat.length, 3 + sectionLength) - 4;
        List<int[]> programs = new ArrayList<>();
        for (int pos = 8; pos + 4 <= sectionEnd; pos += 4) {
            int progNum = ((pat[pos] & 0xFF) << 8) | (pat[pos + 1] & 0xFF);
            int pid = ((pat[pos + 2] & 0x1F) << 8) | (pat[pos + 3] & 0xFF);
            if (progNum != 0 && pid > 0) {
                programs.add(new int[] {progNum, pid});
            }
        }
        return programs;
    }

    private static byte[] collectPsiSection(byte[] tsBytes, int startOffset, int targetPid, int expectedTableId) {
        ByteArrayOutputStream secBuf = null;
        int expectedTotal = -1;

        for (int i = startOffset; i + TS_PACKET_SIZE <= tsBytes.length; i += TS_PACKET_SIZE) {
            if ((tsBytes[i] & 0xFF) != 0x47) {
                continue;
            }
            int pid = ((tsBytes[i + 1] & 0x1F) << 8) | (tsBytes[i + 2] & 0xFF);
            if (pid != targetPid) {
                continue;
            }
            boolean pusi = (tsBytes[i + 1] & 0x40) != 0;
            int payloadStart = getPayloadStart(tsBytes, i);
            if (payloadStart < 0 || payloadStart >= i + TS_PACKET_SIZE) {
                continue;
            }
            int limit = i + TS_PACKET_SIZE;
            if (pusi) {
                int ptr = tsBytes[payloadStart] & 0xFF;
                int secStart = payloadStart + 1 + ptr;
                if (secStart + 3 > limit) {
                    continue;
                }
                int tableId = tsBytes[secStart] & 0xFF;
                if (tableId != expectedTableId) {
                    secBuf = null;
                    expectedTotal = -1;
                    continue;
                }
                int secLen = ((tsBytes[secStart + 1] & 0x0F) << 8) | (tsBytes[secStart + 2] & 0xFF);
                if (secLen < 9 || secLen > 1021) {
                    secBuf = null;
                    expectedTotal = -1;
                    continue;
                }
                expectedTotal = 3 + secLen;
                secBuf = new ByteArrayOutputStream(expectedTotal);
                int avail = Math.min(limit - secStart, expectedTotal);
                secBuf.write(tsBytes, secStart, avail);
                if (secBuf.size() >= expectedTotal) {
                    return secBuf.toByteArray();
                }
            } else if (secBuf != null) {
                int need = expectedTotal - secBuf.size();
                int avail = Math.min(limit - payloadStart, need);
                if (avail > 0) {
                    secBuf.write(tsBytes, payloadStart, avail);
                }
                if (secBuf.size() >= expectedTotal) {
                    return secBuf.toByteArray();
                }
            }
        }
        return null;
    }

    private static final class PesExtractResult {
        final byte[] payload;
        final long firstPts90k;

        PesExtractResult(byte[] payload, long firstPts90k) {
            this.payload = payload;
            this.firstPts90k = firstPts90k;
        }
    }

    private static PesExtractResult extractAudioPesPayloads(byte[] tsBytes, int startOffset, int audioPid) {
        ByteArrayOutputStream pesBuf = new ByteArrayOutputStream(8192);
        ByteArrayOutputStream outAudio = new ByteArrayOutputStream(Math.max(4096, tsBytes.length / 4));
        long firstPts = -1L;
        boolean sawAudioPayload = false;
        boolean firstPayloadMissingPts = false;

        for (int i = startOffset; i + TS_PACKET_SIZE <= tsBytes.length; i += TS_PACKET_SIZE) {
            if ((tsBytes[i] & 0xFF) != 0x47) {
                continue;
            }
            int pid = ((tsBytes[i + 1] & 0x1F) << 8) | (tsBytes[i + 2] & 0xFF);
            if (pid != audioPid) {
                continue;
            }
            int payloadStart = getPayloadStart(tsBytes, i);
            if (payloadStart < 0 || payloadStart >= i + TS_PACKET_SIZE) {
                continue;
            }
            boolean pusi = (tsBytes[i + 1] & 0x40) != 0;
            int chunkLen = (i + TS_PACKET_SIZE) - payloadStart;
            if (pusi && pesBuf.size() > 0) {
                int before = outAudio.size();
                long pts = flushPesPacket(pesBuf.toByteArray(), outAudio);
                if (!sawAudioPayload && outAudio.size() > before) {
                    sawAudioPayload = true;
                    if (pts < 0L) {
                        firstPayloadMissingPts = true;
                    } else {
                        firstPts = pts;
                    }
                }
                pesBuf.reset();
            }
            if (pusi || pesBuf.size() > 0) {
                pesBuf.write(tsBytes, payloadStart, chunkLen);
            }
        }
        if (pesBuf.size() > 0) {
            int before = outAudio.size();
            long pts = flushPesPacket(pesBuf.toByteArray(), outAudio);
            if (!sawAudioPayload && outAudio.size() > before) {
                if (pts < 0L) {
                    firstPayloadMissingPts = true;
                } else {
                    firstPts = pts;
                }
            }
        }
        return new PesExtractResult(outAudio.toByteArray(), firstPayloadMissingPts ? -1L : firstPts);
    }

    private static long flushPesPacket(byte[] pes, ByteArrayOutputStream outAudio) {
        if (pes.length < 9) {
            return -1L;
        }
        if ((pes[0] & 0xFF) != 0x00 || (pes[1] & 0xFF) != 0x00 || (pes[2] & 0xFF) != 0x01) {
            return -1L;
        }
        long pts = -1L;
        int pesLenField = ((pes[4] & 0xFF) << 8) | (pes[5] & 0xFF);
        int endLimit = (pesLenField > 0) ? Math.min(pes.length, 6 + pesLenField) : pes.length;
        int ptsDtsFlags = (pes[7] >> 6) & 0x03;
        int hdrDataLen = pes[8] & 0xFF;
        int dataStart = 9 + hdrDataLen;
        if (dataStart > endLimit) {
            return -1L;
        }
        if ((ptsDtsFlags & 0x02) != 0 && hdrDataLen >= 5 && endLimit >= 14) {
            long p32_30 = (long) ((pes[9] >> 1) & 0x07) << 30;
            long p29_22 = (long) (pes[10] & 0xFF) << 22;
            long p21_15 = (long) ((pes[11] >> 1) & 0x7F) << 15;
            long p14_7 = (long) (pes[12] & 0xFF) << 7;
            long p6_0 = (long) ((pes[13] >> 1) & 0x7F);
            pts = p32_30 | p29_22 | p21_15 | p14_7 | p6_0;
        }
        if (endLimit > dataStart) {
            outAudio.write(pes, dataStart, endLimit - dataStart);
        }
        return pts;
    }

    private static int findFirstAdtsSync(byte[] data) {
        for (int i = 0; i + 7 <= data.length; i++) {
            if ((data[i] & 0xFF) == 0xFF && (data[i + 1] & 0xF6) == 0xF0) {
                int frameLen = ((data[i + 3] & 0x03) << 11)
                        | ((data[i + 4] & 0xFF) << 3)
                        | ((data[i + 5] & 0xE0) >>> 5);
                if (frameLen >= 7 && i + frameLen <= data.length) {
                    if (i + frameLen == data.length) {
                        return i;
                    }
                    int next = i + frameLen;
                    if (next + 2 <= data.length
                            && (data[next] & 0xFF) == 0xFF
                            && (data[next + 1] & 0xF6) == 0xF0) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    /**
     * Builds an ID3v2.4 header containing a single PRIV frame matching Apple HLS packed audio
     * ({@code owner = "com.apple.streaming.transportStreamTimestamp"} + big-endian 64-bit 90kHz PTS).
     */
    public static byte[] buildId3PrivTimestamp(long pts90k) {
        long clamped = pts90k & 0x1FFFFFFFFL;
        int privPayloadLen = ID3_PRIV_OWNER.length + 8;
        int tagBodyLen = 10 + privPayloadLen; // 10-byte PRIV frame header + payload
        byte[] tag = new byte[10 + tagBodyLen];

        // ID3v2.4 header
        tag[0] = 'I';
        tag[1] = 'D';
        tag[2] = '3';
        tag[3] = 4; // major version 2.4
        tag[4] = 0;
        tag[5] = 0;
        writeSyncSafeInt(tag, 6, tagBodyLen);

        // PRIV frame
        tag[10] = 'P';
        tag[11] = 'R';
        tag[12] = 'I';
        tag[13] = 'V';
        writeSyncSafeInt(tag, 14, privPayloadLen);
        tag[18] = 0;
        tag[19] = 0;

        System.arraycopy(ID3_PRIV_OWNER, 0, tag, 20, ID3_PRIV_OWNER.length);
        int ptsOff = 20 + ID3_PRIV_OWNER.length;
        for (int b = 7; b >= 0; b--) {
            tag[ptsOff + (7 - b)] = (byte) ((clamped >>> (b * 8)) & 0xFFL);
        }
        return tag;
    }

    private static void writeSyncSafeInt(byte[] dst, int off, int value) {
        dst[off] = (byte) ((value >>> 21) & 0x7F);
        dst[off + 1] = (byte) ((value >>> 14) & 0x7F);
        dst[off + 2] = (byte) ((value >>> 7) & 0x7F);
        dst[off + 3] = (byte) (value & 0x7F);
    }

    private static byte[] rebuildAudioOnlyTs(byte[] tsBytes, int startOffset, PmtInfo pmt) {
        List<byte[]> packets = new ArrayList<>(Math.max(16, tsBytes.length / TS_PACKET_SIZE / 3));
        byte[] patPacket = buildPatPacket(pmt.programNumber, pmt.pmtPid, 0);
        byte[] pmtPacket = buildAudioOnlyPmtPacket(pmt, 0);
        packets.add(patPacket);
        packets.add(pmtPacket);

        for (int i = startOffset; i + TS_PACKET_SIZE <= tsBytes.length; i += TS_PACKET_SIZE) {
            if ((tsBytes[i] & 0xFF) != 0x47) {
                continue;
            }
            int pid = ((tsBytes[i + 1] & 0x1F) << 8) | (tsBytes[i + 2] & 0xFF);
            if (pid == pmt.audioPid) {
                byte[] pkt = new byte[TS_PACKET_SIZE];
                System.arraycopy(tsBytes, i, pkt, 0, TS_PACKET_SIZE);
                packets.add(pkt);
            }
        }
        if (packets.size() <= 2) {
            return new byte[0];
        }
        byte[] out = new byte[packets.size() * TS_PACKET_SIZE];
        for (int i = 0; i < packets.size(); i++) {
            System.arraycopy(packets.get(i), 0, out, i * TS_PACKET_SIZE, TS_PACKET_SIZE);
        }
        return out;
    }

    public static byte[] buildPatPacket(int programNumber, int pmtPid, int continuityCounter) {
        // Section: 13 bytes before CRC + 4 CRC = 17 bytes; section_length = 14 -> wait: 5 (hdr rest) + 4 (prog) + 4 (crc) = 13!
        byte[] sec = new byte[16]; // table_id(1) + len(2) + tsid(2) + ver(1) + secNum(1) + lastSec(1) + prog(4) + crc(4) = 16 bytes
        sec[0] = 0x00;
        int secLen = sec.length - 3; // 13
        sec[1] = (byte) (0xB0 | ((secLen >> 8) & 0x0F));
        sec[2] = (byte) (secLen & 0xFF);
        sec[3] = 0x00;
        sec[4] = 0x01; // transport_stream_id
        sec[5] = (byte) 0xC1; // current_next_indicator = 1
        sec[6] = 0x00;
        sec[7] = 0x00;
        sec[8] = (byte) ((programNumber >> 8) & 0xFF);
        sec[9] = (byte) (programNumber & 0xFF);
        sec[10] = (byte) (0xE0 | ((pmtPid >> 8) & 0x1F));
        sec[11] = (byte) (pmtPid & 0xFF);
        int crc = mpeg2Crc32(sec, 0, sec.length - 4);
        writeInt32(sec, sec.length - 4, crc);
        return wrapSinglePsiPacket(0x0000, continuityCounter, sec);
    }

    public static byte[] buildAudioOnlyPmtPacket(PmtInfo pmt, int continuityCounter) {
        int descLen = countCompleteTlvBytes(pmt.esDescriptors, 120);
        int esLen = 5 + descLen;
        int bodyLen = 12 + esLen + 4; // 3 hdr + 9 pmt_fixed + esLen + 4 crc
        byte[] sec = new byte[bodyLen];
        int secLen = bodyLen - 3;
        sec[0] = 0x02; // table_id PMT
        sec[1] = (byte) (0xB0 | ((secLen >> 8) & 0x0F));
        sec[2] = (byte) (secLen & 0xFF);
        sec[3] = (byte) ((pmt.programNumber >> 8) & 0xFF);
        sec[4] = (byte) (pmt.programNumber & 0xFF);
        sec[5] = (byte) 0xC1;
        sec[6] = 0x00;
        sec[7] = 0x00;
        sec[8] = (byte) (0xE0 | ((pmt.audioPid >> 8) & 0x1F)); // PCR_PID = audioPid
        sec[9] = (byte) (pmt.audioPid & 0xFF);
        sec[10] = (byte) 0xF0;
        sec[11] = 0x00; // program_info_length = 0

        sec[12] = (byte) (pmt.audioStreamType & 0xFF);
        sec[13] = (byte) (0xE0 | ((pmt.audioPid >> 8) & 0x1F));
        sec[14] = (byte) (pmt.audioPid & 0xFF);
        sec[15] = (byte) (0xF0 | ((descLen >> 8) & 0x0F));
        sec[16] = (byte) (descLen & 0xFF);
        if (descLen > 0) {
            System.arraycopy(pmt.esDescriptors, 0, sec, 17, descLen);
        }

        int crc = mpeg2Crc32(sec, 0, sec.length - 4);
        writeInt32(sec, sec.length - 4, crc);
        return wrapSinglePsiPacket(pmt.pmtPid, continuityCounter, sec);
    }

    /**
     * Returns the largest prefix length &lt;= {@code maxBytes} consisting solely of complete
     * ISO/IEC 13818-1 TLV descriptors ({@code tag(1) + length(1) + payload(length)}).
     */
    static int countCompleteTlvBytes(byte[] descriptors, int maxBytes) {
        if (descriptors == null || descriptors.length == 0 || maxBytes <= 0) {
            return 0;
        }
        int limit = Math.min(descriptors.length, maxBytes);
        int pos = 0;
        while (pos + 2 <= limit) {
            int len = descriptors[pos + 1] & 0xFF;
            int next = pos + 2 + len;
            if (next > limit) {
                break;
            }
            pos = next;
        }
        return pos;
    }

    private static byte[] wrapSinglePsiPacket(int pid, int cc, byte[] section) {
        byte[] pkt = new byte[TS_PACKET_SIZE];
        pkt[0] = 0x47;
        pkt[1] = (byte) (0x40 | ((pid >> 8) & 0x1F));
        pkt[2] = (byte) (pid & 0xFF);
        pkt[3] = (byte) (0x10 | (cc & 0x0F));
        pkt[4] = 0x00; // pointer_field = 0
        int maxCopy = Math.min(section.length, TS_PACKET_SIZE - 5);
        System.arraycopy(section, 0, pkt, 5, maxCopy);
        for (int i = 5 + maxCopy; i < TS_PACKET_SIZE; i++) {
            pkt[i] = (byte) 0xFF;
        }
        return pkt;
    }

    public static int mpeg2Crc32(byte[] data, int offset, int length) {
        int crc = 0xFFFFFFFF;
        for (int i = offset; i < offset + length; i++) {
            int b = data[i] & 0xFF;
            crc ^= (b << 24);
            for (int bit = 0; bit < 8; bit++) {
                if ((crc & 0x80000000) != 0) {
                    crc = (crc << 1) ^ 0x04C11DB7;
                } else {
                    crc <<= 1;
                }
            }
        }
        return crc;
    }

    private static void writeInt32(byte[] dst, int off, int val) {
        dst[off] = (byte) ((val >>> 24) & 0xFF);
        dst[off + 1] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 3] = (byte) (val & 0xFF);
    }

    private static int findFirstSyncOffset(byte[] tsBytes) {
        int maxProbe = Math.min(tsBytes.length - TS_PACKET_SIZE, TS_PACKET_SIZE * 2);
        for (int off = 0; off <= maxProbe; off++) {
            if ((tsBytes[off] & 0xFF) == 0x47) {
                boolean secondOk = off + TS_PACKET_SIZE >= tsBytes.length
                        || (tsBytes[off + TS_PACKET_SIZE] & 0xFF) == 0x47;
                boolean thirdOk = off + (TS_PACKET_SIZE * 2) >= tsBytes.length
                        || (tsBytes[off + (TS_PACKET_SIZE * 2)] & 0xFF) == 0x47;
                if (secondOk && thirdOk) {
                    return off;
                }
            }
        }
        return -1;
    }

    private static int getPayloadStart(byte[] tsBytes, int pktOff) {
        int afc = (tsBytes[pktOff + 3] >> 4) & 0x03;
        if ((afc & 0x01) == 0) {
            return -1;
        }
        int off = pktOff + 4;
        if ((afc & 0x02) != 0) {
            if (off >= pktOff + TS_PACKET_SIZE) {
                return -1;
            }
            int afl = tsBytes[off] & 0xFF;
            off += 1 + afl;
        }
        return off;
    }
}
