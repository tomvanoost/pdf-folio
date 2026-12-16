package javax.sound.sampled;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Minimal stand-in for Java's javax.sound.sampled.AudioFormat, which Android doesn't have.
 * Only what the pure-Java MP3 encoder (jump3r's LameEncoder) uses.
 */
public class AudioFormat {
    public static class Encoding {
        public static final Encoding PCM_SIGNED = new Encoding("PCM_SIGNED");
        private final String name;
        public Encoding(String name) { this.name = name; }
        @Override public String toString() { return name; }
        @Override public boolean equals(Object o) { return o instanceof Encoding && name.equals(o.toString()); }
        @Override public int hashCode() { return name.hashCode(); }
    }

    private final Encoding encoding;
    private final float sampleRate;
    private final int sampleSizeInBits, channels, frameSize;
    private final float frameRate;
    private final boolean bigEndian;
    private final Map<String, Object> props;

    public AudioFormat(Encoding encoding, float sampleRate, int sampleSizeInBits, int channels, int frameSize, float frameRate,
                       boolean bigEndian, Map<String, Object> properties) {
        this.encoding = encoding; this.sampleRate = sampleRate; this.sampleSizeInBits = sampleSizeInBits; this.channels = channels;
        this.frameSize = frameSize; this.frameRate = frameRate; this.bigEndian = bigEndian;
        this.props = properties == null ? new HashMap<>() : new HashMap<>(properties);
    }

    public AudioFormat(float sampleRate, int sampleSizeInBits, int channels, boolean signed, boolean bigEndian) {
        this(Encoding.PCM_SIGNED, sampleRate, sampleSizeInBits, channels, channels * ((sampleSizeInBits + 7) / 8), sampleRate, bigEndian, null);
    }

    public Encoding getEncoding() { return encoding; }
    public float getSampleRate() { return sampleRate; }
    public int getSampleSizeInBits() { return sampleSizeInBits; }
    public int getChannels() { return channels; }
    public int getFrameSize() { return frameSize; }
    public float getFrameRate() { return frameRate; }
    public boolean isBigEndian() { return bigEndian; }
    public Map<String, Object> properties() { return Collections.unmodifiableMap(props); }
    public Object getProperty(String key) { return props.get(key); }
}
