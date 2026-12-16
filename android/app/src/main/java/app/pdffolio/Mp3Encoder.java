package app.pdffolio;

import de.sciss.jump3r.lowlevel.LameEncoder;
import javax.sound.sampled.AudioFormat;

/** Java wrapper around the pure-Java LAME encoder (keeps the javax.sound stand-in out of Kotlin). */
public final class Mp3Encoder {
    private final LameEncoder enc;

    public Mp3Encoder(int sampleRate, int kbps) {
        enc = new LameEncoder(new AudioFormat(sampleRate, 16, 1, true, false), kbps,
            LameEncoder.CHANNEL_MODE_MONO, LameEncoder.QUALITY_MIDDLE, false);
    }

    public int pcmBufferSize() { return enc.getPCMBufferSize(); }
    public int mp3BufferSize() { return enc.getMP3BufferSize(); }
    public int encode(byte[] pcm, int off, int len, byte[] out) { return enc.encodeBuffer(pcm, off, len, out); }
    public int finish(byte[] out) { return enc.encodeFinish(out); }
    public void close() { enc.close(); }
}
