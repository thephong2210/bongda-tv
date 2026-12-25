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
        int pesLen = 8 + audioPayload.length;
        pkt[pos++] = (byte) ((pesLen >> 8) & 0xFF);
        pkt[pos++] = (byte) (pesLen & 0xFF);
        pkt[pos++] = (byte) 0x80;
        pkt[pos++] = (byte) 0x80; // PTS flag = 1
        pkt[pos++] = 0x05;        // header data len = 5
        pkt[pos++] = (byte) (0x21 | (((pts90k >> 30) & 0x07) << 1));
        pkt[pos++] = (byte) ((pts90k >> 22) & 0xFF);
        pkt[pos++] = (byte) (0x01 | (((pts90k >> 15) & 0x7F) << 1));
        pkt[pos++] = (byte) ((pts90k >> 7) & 0xFF);
        pkt[pos++] = (byte) (0x01 | ((pts90k & 0x7F) << 1));
        System.arraycopy(audioPayload, 0, pkt, pos, Math.min(audioPayload.length, 188 - pos));
        return pkt;
    }
}
