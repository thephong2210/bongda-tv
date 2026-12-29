package com.bongda.tv.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

public final class TsAudioRepackagerTest {

    @Test
    public void repackageAac_withStandardPids_producesId3PrivAndAdts() {
        byte[] adts = buildTwoAdtsFrames();
        long pts90k = 90_000L * 123L; // 123 seconds in 90kHz ticks
        byte[] ts = buildMixedTs(0x100, 0x101, 0x1B, TsAudioRepackager.STREAM_TYPE_AAC_ADTS, adts, pts90k);

        TsAudioRepackager.RepackagedAudio res = TsAudioRepackager.repackageAudio(ts);
        assertNotNull(res);
        assertEquals(TsAudioRepackager.OutputFormat.AAC_PACKED, res.format);
        assertEquals(0x101, res.audioPid);
        assertEquals(pts90k, res.pts90k);
        assertTrue(res.data.length > 60 + adts.length);
        assertEquals('I', res.data[0]);
        assertEquals('D', res.data[1]);
        assertEquals('3', res.data[2]);
        assertEquals(4, res.data[3]);
        assertEquals('P', res.data[10]);
        assertEquals('R', res.data[11]);
        assertEquals('I', res.data[12]);
        assertEquals('V', res.data[13]);

        // Verify ADTS sync preserved directly after ID3 header
        String asAscii = new String(res.data, StandardCharsets.US_ASCII);
        assertTrue(asAscii.contains("com.apple.streaming.transportStreamTimestamp"));
        int id3Body = ((res.data[6] & 0x7F) << 21)
                | ((res.data[7] & 0x7F) << 14)
                | ((res.data[8] & 0x7F) << 7)
                | (res.data[9] & 0x7F);
        int adtsStart = 10 + id3Body;
        assertEquals(0xFF, res.data[adtsStart] & 0xFF);
        assertEquals(0xF0, res.data[adtsStart + 1] & 0xF6);
    }

    @Test
    public void repackageAudio_withInverted88212Pids_discoversAudio0x100Dynamically() {
        // Real 88.212.15.50 layout: Audio = 0x100, Video = 0x101 (MP2 audio stream_type 0x04)
        byte[] mp2Payload = new byte[] {
                (byte) 0xFF, (byte) 0xFC, (byte) 0x80, 0x00, 0x11, 0x22, 0x33, 0x44,
                0x55, 0x66, 0x77, (byte) 0x88
        };
        byte[] ts = buildMixedTs(
                0x101, // inverted videoPid!
                0x100, // inverted audioPid!
                0x24,  // HEVC video
                TsAudioRepackager.STREAM_TYPE_MP2_AUDIO,
                mp2Payload,
                180_000L);

        TsAudioRepackager.RepackagedAudio res = TsAudioRepackager.repackageAudio(ts);
        assertNotNull(res);
        assertEquals(TsAudioRepackager.OutputFormat.TS_AUDIO_ONLY, res.format);
        assertEquals(0x100, res.audioPid);
        assertEquals(0, res.data.length % TsAudioRepackager.TS_PACKET_SIZE);

        // Verify rewritten PMT strips video PID and sets PCR_PID = 0x100
        TsAudioRepackager.PmtInfo pmtAfter = TsAudioRepackager.inspectPatAndPmt(res.data, 0);
        assertNotNull(pmtAfter);
        assertEquals(0x100, pmtAfter.audioPid);
        assertEquals(TsAudioRepackager.STREAM_TYPE_MP2_AUDIO, pmtAfter.audioStreamType);

        // Ensure zero packets with video PID 0x101 remain
        for (int i = 0; i + 188 <= res.data.length; i += 188) {
            int pid = ((res.data[i + 1] & 0x1F) << 8) | (res.data[i + 2] & 0xFF);
            assertTrue("Video PID 0x101 must be stripped", pid != 0x101);
        }
    }

    @Test
    public void inspectPatAndPmt_invalidOrEmptyData_returnsNullGracefully() {
        assertNull(TsAudioRepackager.repackageAudio(null));
        assertNull(TsAudioRepackager.repackageAudio(new byte[16]));
    }

    @Test
    public void countCompleteTlvBytes_neverSplitsDescriptorMidLength() {
        // Two descriptors: [tag=0x0A, len=4, 4 bytes] (6 bytes) + [tag=0x59, len=8, 8 bytes] (10 bytes)
        byte[] desc = new byte[16];
        desc[0] = 0x0A;
        desc[1] = 4;
        desc[6] = 0x59;
        desc[7] = 8;

        assertEquals(0, TsAudioRepackager.countCompleteTlvBytes(desc, 5));
        assertEquals(6, TsAudioRepackager.countCompleteTlvBytes(desc, 6));
        assertEquals(6, TsAudioRepackager.countCompleteTlvBytes(desc, 12));
        assertEquals(16, TsAudioRepackager.countCompleteTlvBytes(desc, 120));
        assertEquals(0, TsAudioRepackager.countCompleteTlvBytes(null, 120));
    }

    @Test
    public void repackageAudio_skipsLeadingGarbageAndMasks33BitPts() {
        byte[] adts = buildTwoAdtsFrames();
        long pts33Bit = (1L << 33) - 10L;
        byte[] rawTs = buildMixedTs(0x100, 0x101, 0x1B, TsAudioRepackager.STREAM_TYPE_AAC_ADTS, adts, pts33Bit);
        byte[] withGarbage = new byte[rawTs.length + 17];
        System.arraycopy(rawTs, 0, withGarbage, 17, rawTs.length);

        TsAudioRepackager.RepackagedAudio res = TsAudioRepackager.repackageAudio(withGarbage);
        assertNotNull(res);
        assertEquals(TsAudioRepackager.OutputFormat.AAC_PACKED, res.format);
        assertEquals(pts33Bit, res.pts90k);

        byte[] id3 = TsAudioRepackager.buildId3PrivTimestamp(pts33Bit | (1L << 40));
        long decodedPts = 0L;
        int ptsOff = id3.length - 8;
        for (int i = 0; i < 8; i++) {
            decodedPts = (decodedPts << 8) | (id3[ptsOff + i] & 0xFFL);
        }
        assertEquals(pts33Bit, decodedPts);
    }

    @Test
    public void buildAudioOnlyPmtPacket_preservesCompleteDescriptorsOnly() {
        byte[] rawDesc = new byte[126];
        // First descriptor: 60 bytes total (tag, len=58, body)
        rawDesc[0] = 0x0A;
        rawDesc[1] = 58;
        // Second descriptor: 66 bytes total (would reach 126 > 120 limit, must be dropped cleanly)
        rawDesc[60] = 0x0B;
        rawDesc[61] = 64;

        TsAudioRepackager.PmtInfo info = new TsAudioRepackager.PmtInfo(
                0x1000, 1, 0x101, TsAudioRepackager.STREAM_TYPE_MP2_AUDIO, rawDesc);
        byte[] pkt = TsAudioRepackager.buildAudioOnlyPmtPacket(info, 3);
        assertEquals(188, pkt.length);
        // es_info_length is at section bytes 15..16 -> packet offset 5 + 15 = 20..21
        int esInfoLen = ((pkt[20] & 0x0F) << 8) | (pkt[21] & 0xFF);
        assertEquals(60, esInfoLen);
        assertEquals(3, pkt[3] & 0x0F);
    }

    @Test
    public void repackageAac_withoutPts_fallsBackToAudioOnlyTsInsteadOfForgingZeroPts() {
        byte[] adts = buildTwoAdtsFrames();
        byte[] ts = buildMixedTs(0x100, 0x101, 0x1B, TsAudioRepackager.STREAM_TYPE_AAC_ADTS, adts, -1L);
        TsAudioRepackager.RepackagedAudio res = TsAudioRepackager.repackageAudio(ts);
        assertNotNull(res);
        assertEquals(TsAudioRepackager.OutputFormat.TS_AUDIO_ONLY, res.format);
        assertEquals(0x101, res.audioPid);
        assertEquals(0, res.data.length % TsAudioRepackager.TS_PACKET_SIZE);
    }

    @Test
    public void repackageAac_firstPesMissingPtsFollowedByPts_fallsBackToAudioOnlyTs() throws Exception {
        byte[] adts = buildTwoAdtsFrames();
        ByteArrayOutputStream ts = new ByteArrayOutputStream();
        ts.write(TsAudioRepackager.buildPatPacket(1, 0x1000, 0));
        ts.write(buildTwoStreamPmtPacket(0x1000, 1, 0x100, 0x1B, 0x101, TsAudioRepackager.STREAM_TYPE_AAC_ADTS));
        ts.write(buildAudioPesTsPacket(0x101, adts, -1L));
        ts.write(buildAudioPesTsPacket(0x101, adts, 90_000L * 5L));

        TsAudioRepackager.RepackagedAudio res = TsAudioRepackager.repackageAudio(ts.toByteArray());
        assertNotNull(res);
        assertEquals(TsAudioRepackager.OutputFormat.TS_AUDIO_ONLY, res.format);
    }

    @Test
    public void repackageAudio_rejectsRandomBytesWithOnlyTwoStraySyncBytes() {
        byte[] junk = new byte[TsAudioRepackager.TS_PACKET_SIZE * 4];
        junk[10] = 0x47;
        junk[10 + TsAudioRepackager.TS_PACKET_SIZE] = 0x47;
        assertNull(TsAudioRepackager.repackageAudio(junk));
    }

    private static byte[] buildTwoAdtsFrames() {
        byte[] out = new byte[14];
        writeAdtsFrame(out, 0, 7);
        writeAdtsFrame(out, 7, 7);
        return out;
    }

    private static void writeAdtsFrame(byte[] dst, int off, int frameLen) {
        dst[off] = (byte) 0xFF;
        dst[off + 1] = (byte) 0xF1; // MPEG-4 ADTS, no CRC
        dst[off + 2] = 0x50;        // AAC-LC, 44.1kHz
        dst[off + 3] = (byte) (0x80 | ((frameLen >> 11) & 0x03));
        dst[off + 4] = (byte) ((frameLen >> 3) & 0xFF);
        dst[off + 5] = (byte) (((frameLen & 0x07) << 5) | 0x1F);
        dst[off + 6] = (byte) 0xFC;
    }

    private static byte[] buildMixedTs(
            int videoPid,
            int audioPid,
            int videoStreamType,
            int audioStreamType,
            byte[] audioPayload,
            long pts90k) {
        int pmtPid = 0x1000;
        int progNum = 1;
        ByteArrayOutputStream ts = new ByteArrayOutputStream();
        try {
            ts.write(TsAudioRepackager.buildPatPacket(progNum, pmtPid, 0));
            ts.write(buildTwoStreamPmtPacket(pmtPid, progNum, videoPid, videoStreamType, audioPid, audioStreamType));
            ts.write(buildDummyVideoTsPacket(videoPid));
            ts.write(buildAudioPesTsPacket(audioPid, audioPayload, pts90k));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return ts.toByteArray();
    }

    private static byte[] buildTwoStreamPmtPacket(
            int pmtPid, int progNum, int videoPid, int videoType, int audioPid, int audioType) {
        // 3 hdr + 9 fixed + 5 videoES + 5 audioES + 4 crc = 26 bytes
        byte[] sec = new byte[26];
        int secLen = sec.length - 3;
        sec[0] = 0x02;
        sec[1] = (byte) (0xB0 | ((secLen >> 8) & 0x0F));
        sec[2] = (byte) (secLen & 0xFF);
        sec[3] = (byte) ((progNum >> 8) & 0xFF);
        sec[4] = (byte) (progNum & 0xFF);
        sec[5] = (byte) 0xC1;
        sec[6] = 0x00;
        sec[7] = 0x00;
        sec[8] = (byte) (0xE0 | ((videoPid >> 8) & 0x1F));
        sec[9] = (byte) (videoPid & 0xFF);
        sec[10] = (byte) 0xF0;
        sec[11] = 0x00;

        sec[12] = (byte) (videoType & 0xFF);
        sec[13] = (byte) (0xE0 | ((videoPid >> 8) & 0x1F));
        sec[14] = (byte) (videoPid & 0xFF);
        sec[15] = (byte) 0xF0;
        sec[16] = 0x00;

        sec[17] = (byte) (audioType & 0xFF);
        sec[18] = (byte) (0xE0 | ((audioPid >> 8) & 0x1F));
        sec[19] = (byte) (audioPid & 0xFF);
        sec[20] = (byte) 0xF0;
        sec[21] = 0x00;

        int crc = TsAudioRepackager.mpeg2Crc32(sec, 0, sec.length - 4);
        sec[22] = (byte) ((crc >>> 24) & 0xFF);
        sec[23] = (byte) ((crc >>> 16) & 0xFF);
        sec[24] = (byte) ((crc >>> 8) & 0xFF);
        sec[25] = (byte) (crc & 0xFF);

        byte[] pkt = new byte[188];
        pkt[0] = 0x47;
        pkt[1] = (byte) (0x40 | ((pmtPid >> 8) & 0x1F));
        pkt[2] = (byte) (pmtPid & 0xFF);
        pkt[3] = 0x10;
        pkt[4] = 0x00;
        System.arraycopy(sec, 0, pkt, 5, sec.length);
        for (int i = 5 + sec.length; i < 188; i++) pkt[i] = (byte) 0xFF;
        return pkt;
    }

    private static byte[] buildDummyVideoTsPacket(int videoPid) {
        byte[] pkt = new byte[188];
        pkt[0] = 0x47;
        pkt[1] = (byte) (0x40 | ((videoPid >> 8) & 0x1F));
        pkt[2] = (byte) (videoPid & 0xFF);
        pkt[3] = 0x10;
        pkt[4] = 0x00;
        pkt[5] = 0x00;
        pkt[6] = 0x01;
        pkt[7] = (byte) 0xE0;
        return pkt;
    }

    private static byte[] buildAudioPesTsPacket(int audioPid, byte[] audioPayload, long pts90k) {
        byte[] pkt = new byte[188];
        pkt[0] = 0x47;
        pkt[1] = (byte) (0x40 | ((audioPid >> 8) & 0x1F));
        pkt[2] = (byte) (audioPid & 0xFF);
        pkt[3] = 0x10;
        int pos = 4;
        // PES header (14 bytes with 5-byte PTS)
        pkt[pos++] = 0x00;
        pkt[pos++] = 0x00;
        pkt[pos++] = 0x01;
        pkt[pos++] = (byte) 0xC0; // audio stream id
        int pesLen = (pts90k >= 0L ? 8 : 3) + audioPayload.length;
        pkt[pos++] = (byte) ((pesLen >> 8) & 0xFF);
        pkt[pos++] = (byte) (pesLen & 0xFF);
        pkt[pos++] = (byte) 0x80;
        if (pts90k >= 0L) {
            pkt[pos++] = (byte) 0x80; // PTS flag = 1
            pkt[pos++] = 0x05;        // header data len = 5
            pkt[pos++] = (byte) (0x21 | (((pts90k >> 30) & 0x07) << 1));
            pkt[pos++] = (byte) ((pts90k >> 22) & 0xFF);
            pkt[pos++] = (byte) (0x01 | (((pts90k >> 15) & 0x7F) << 1));
            pkt[pos++] = (byte) ((pts90k >> 7) & 0xFF);
            pkt[pos++] = (byte) (0x01 | ((pts90k & 0x7F) << 1));
        } else {
            pkt[pos++] = 0x00;        // no PTS/DTS
            pkt[pos++] = 0x00;        // header data len = 0
        }
        System.arraycopy(audioPayload, 0, pkt, pos, Math.min(audioPayload.length, 188 - pos));
        return pkt;
    }

    @Test
    public void inspectPatAndPmt_skipsCorruptSectionLengthAbove1021() {
        byte[] badPat = new byte[188 * 3];
        for (int p = 0; p < 3; p++) {
            badPat[p * 188] = 0x47;
        }
        // PUSI on PID 0 with section_length = 0x0FFF (4095 > 1021)
        badPat[1] = 0x40;
        badPat[2] = 0x00;
        badPat[3] = 0x10;
        badPat[4] = 0x00; // pointer
        badPat[5] = 0x00; // PAT table_id
        badPat[6] = (byte) 0xBF;
        badPat[7] = (byte) 0xFF;
        assertEquals(null, TsAudioRepackager.inspectPatAndPmt(badPat, 0));
    }

    @Test
    public void inspectPatAndPmt_mptsFallsBackToSecondProgramWithSupportedAudio() throws Exception {
        byte[] adts = buildTwoAdtsFrames();
        long pts90k = 90_000L * 42L;
        ByteArrayOutputStream ts = new ByteArrayOutputStream();
        // Multi-program PAT: program 1 -> PMT 0x1000 (video-only), program 2 -> PMT 0x1001 (HEVC + AAC-ADTS)
        ts.write(buildMultiProgramPatPacket(new int[][] {{1, 0x1000}, {2, 0x1001}}));
        ts.write(buildVideoOnlyPmtPacket(0x1000, 1, 0x100, 0x1B));
        ts.write(buildTwoStreamPmtPacket(0x1001, 2, 0x200, 0x24, 0x201, TsAudioRepackager.STREAM_TYPE_AAC_ADTS));
        ts.write(buildDummyVideoTsPacket(0x100));
        ts.write(buildDummyVideoTsPacket(0x200));
        ts.write(buildAudioPesTsPacket(0x201, adts, pts90k));

        byte[] bytes = ts.toByteArray();
        TsAudioRepackager.PmtInfo pmt = TsAudioRepackager.inspectPatAndPmt(bytes, 0);
        assertNotNull("MPTS must scan past program 1 when program 1 has no audio PID", pmt);
        assertEquals(2, pmt.programNumber);
        assertEquals(0x1001, pmt.pmtPid);
        assertEquals(0x201, pmt.audioPid);
        assertEquals(TsAudioRepackager.STREAM_TYPE_AAC_ADTS, pmt.audioStreamType);

        TsAudioRepackager.RepackagedAudio res = TsAudioRepackager.repackageAudio(bytes);
        assertNotNull(res);
        assertEquals(TsAudioRepackager.OutputFormat.AAC_PACKED, res.format);
        assertEquals(0x201, res.audioPid);
        assertEquals(pts90k, res.pts90k);
    }

    @Test
    public void repackageAudio_supportsEac3StreamType0x87() {
        byte[] eac3Payload = new byte[] {
                0x0B, 0x77, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06,
                0x07, 0x08, 0x09, 0x0A
        };
        byte[] ts = buildMixedTs(
                0x100,
                0x102,
                0x24,
                TsAudioRepackager.STREAM_TYPE_EAC3,
                eac3Payload,
                90_000L * 10L);

        TsAudioRepackager.PmtInfo pmt = TsAudioRepackager.inspectPatAndPmt(ts, 0);
        assertNotNull(pmt);
        assertEquals(0x102, pmt.audioPid);
        assertEquals(TsAudioRepackager.STREAM_TYPE_EAC3, pmt.audioStreamType);

        TsAudioRepackager.RepackagedAudio res = TsAudioRepackager.repackageAudio(ts);
        assertNotNull(res);
        assertEquals(TsAudioRepackager.OutputFormat.TS_AUDIO_ONLY, res.format);
        assertEquals(0x102, res.audioPid);
        assertEquals(TsAudioRepackager.STREAM_TYPE_EAC3, res.streamType);

        TsAudioRepackager.PmtInfo outPmt = TsAudioRepackager.inspectPatAndPmt(res.data, 0);
        assertNotNull(outPmt);
        assertEquals(0x102, outPmt.audioPid);
        assertEquals(TsAudioRepackager.STREAM_TYPE_EAC3, outPmt.audioStreamType);
    }

    private static byte[] buildMultiProgramPatPacket(int[][] programs) {
        int progBytes = programs.length * 4;
        byte[] sec = new byte[8 + progBytes + 4];
        sec[0] = 0x00;
        int secLen = sec.length - 3;
        sec[1] = (byte) (0xB0 | ((secLen >> 8) & 0x0F));
        sec[2] = (byte) (secLen & 0xFF);
        sec[3] = 0x00;
        sec[4] = 0x01;
        sec[5] = (byte) 0xC1;
        sec[6] = 0x00;
        sec[7] = 0x00;
        int pos = 8;
        for (int[] p : programs) {
            sec[pos++] = (byte) ((p[0] >> 8) & 0xFF);
            sec[pos++] = (byte) (p[0] & 0xFF);
            sec[pos++] = (byte) (0xE0 | ((p[1] >> 8) & 0x1F));
            sec[pos++] = (byte) (p[1] & 0xFF);
        }
        int crc = TsAudioRepackager.mpeg2Crc32(sec, 0, sec.length - 4);
        sec[pos++] = (byte) ((crc >>> 24) & 0xFF);
        sec[pos++] = (byte) ((crc >>> 16) & 0xFF);
        sec[pos++] = (byte) ((crc >>> 8) & 0xFF);
        sec[pos] = (byte) (crc & 0xFF);

        byte[] pkt = new byte[188];
        pkt[0] = 0x47;
        pkt[1] = 0x40;
        pkt[2] = 0x00;
        pkt[3] = 0x10;
        pkt[4] = 0x00;
        System.arraycopy(sec, 0, pkt, 5, sec.length);
        for (int i = 5 + sec.length; i < 188; i++) pkt[i] = (byte) 0xFF;
        return pkt;
    }

    private static byte[] buildVideoOnlyPmtPacket(int pmtPid, int progNum, int videoPid, int videoType) {
        byte[] sec = new byte[21]; // 3 hdr + 9 fixed + 5 videoES + 4 crc
        int secLen = sec.length - 3;
        sec[0] = 0x02;
        sec[1] = (byte) (0xB0 | ((secLen >> 8) & 0x0F));
        sec[2] = (byte) (secLen & 0xFF);
        sec[3] = (byte) ((progNum >> 8) & 0xFF);
        sec[4] = (byte) (progNum & 0xFF);
        sec[5] = (byte) 0xC1;
        sec[6] = 0x00;
        sec[7] = 0x00;
        sec[8] = (byte) (0xE0 | ((videoPid >> 8) & 0x1F));
        sec[9] = (byte) (videoPid & 0xFF);
        sec[10] = (byte) 0xF0;
        sec[11] = 0x00;
        sec[12] = (byte) (videoType & 0xFF);
        sec[13] = (byte) (0xE0 | ((videoPid >> 8) & 0x1F));
        sec[14] = (byte) (videoPid & 0xFF);
        sec[15] = (byte) 0xF0;
        sec[16] = 0x00;

        int crc = TsAudioRepackager.mpeg2Crc32(sec, 0, sec.length - 4);
        sec[17] = (byte) ((crc >>> 24) & 0xFF);
        sec[18] = (byte) ((crc >>> 16) & 0xFF);
        sec[19] = (byte) ((crc >>> 8) & 0xFF);
        sec[20] = (byte) (crc & 0xFF);

        byte[] pkt = new byte[188];
        pkt[0] = 0x47;
        pkt[1] = (byte) (0x40 | ((pmtPid >> 8) & 0x1F));
        pkt[2] = (byte) (pmtPid & 0xFF);
        pkt[3] = 0x10;
        pkt[4] = 0x00;
        System.arraycopy(sec, 0, pkt, 5, sec.length);
        for (int i = 5 + sec.length; i < 188; i++) pkt[i] = (byte) 0xFF;
        return pkt;
    }
}
