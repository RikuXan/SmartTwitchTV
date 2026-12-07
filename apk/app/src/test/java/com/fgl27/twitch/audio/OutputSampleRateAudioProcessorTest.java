package com.fgl27.twitch.audio;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor.AudioFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

import org.junit.Test;

public class OutputSampleRateAudioProcessorTest {

    private static final int OUT_RATE = 48_000;
    private static final int IN_RATE = 44_100;

    @Test
    public void leavesStreamsAtTheOutputRateAlone() throws Exception {
        OutputSampleRateAudioProcessor processor = new OutputSampleRateAudioProcessor(OUT_RATE);
        AudioFormat format = new AudioFormat(OUT_RATE, 2, C.ENCODING_PCM_16BIT);

        assertEquals(format, processor.configure(format));
        assertFalse(processor.isActive());
    }

    @Test
    public void reportsTheOutputRateForOtherRates() throws Exception {
        OutputSampleRateAudioProcessor processor = new OutputSampleRateAudioProcessor(OUT_RATE);

        AudioFormat output = processor.configure(new AudioFormat(IN_RATE, 2, C.ENCODING_PCM_16BIT));

        assertTrue(processor.isActive());
        assertEquals(OUT_RATE, output.sampleRate);
        assertEquals(2, output.channelCount);
        assertEquals(C.ENCODING_PCM_16BIT, output.encoding);
    }

    @Test
    public void resamplesASineWithoutAudibleError() throws Exception {
        double frequency = 1000;
        short[] input = sine(frequency, IN_RATE, IN_RATE / 2, 2, 0.5);

        short[] output = process(newProcessor(2), input, 2, new int[] {input.length / 2});

        int frames = output.length / 2;
        int skip = OutputSampleRateAudioProcessor.HALF_TAPS * 2;
        double maxError = 0;
        for (int n = skip; n < frames; n++) {
            double expected = 0.5 * Short.MAX_VALUE * Math.sin(2 * Math.PI * frequency * n / OUT_RATE);
            for (int channel = 0; channel < 2; channel++) {
                maxError = Math.max(maxError, Math.abs(output[n * 2 + channel] - expected));
            }
        }
        assertTrue("max error " + maxError, maxError < 0.001 * Short.MAX_VALUE);
    }

    @Test
    public void suppressesTheImageOfAHighTone() throws Exception {
        double frequency = 15_000;
        short[] input = sine(frequency, IN_RATE, IN_RATE, 1, 0.5);

        short[] output = process(newProcessor(1), input, 1, new int[] {input.length});

        double tone = amplitude(output, OUT_RATE, frequency);
        double image = amplitude(output, OUT_RATE, OUT_RATE - (IN_RATE - frequency));
        assertTrue("tone " + tone, tone > 0.45 * Short.MAX_VALUE);
        assertTrue("image " + image, image < 0.001 * tone);
    }

    @Test
    public void outputDoesNotDependOnInputChunking() throws Exception {
        short[] input = noise(IN_RATE / 4, 2, 1);
        Random random = new Random(2);
        int[] chunks = new int[200];
        for (int i = 0; i < chunks.length; i++) {
            chunks[i] = 1 + random.nextInt(1500);
        }

        short[] whole = process(newProcessor(2), input, 2, new int[] {input.length / 2});
        short[] chunked = process(newProcessor(2), input, 2, chunks);

        assertArrayEquals(whole, chunked);
    }

    @Test
    public void producesTheRatioOfFramesWithoutDrift() throws Exception {
        int inputFrames = IN_RATE * 10;
        short[] input = noise(inputFrames, 1, 3);

        short[] output = process(newProcessor(1), input, 1, new int[] {inputFrames});

        long expected = (long) (inputFrames - OutputSampleRateAudioProcessor.HALF_TAPS) * OUT_RATE / IN_RATE;
        assertTrue("frames " + output.length + " expected ~" + expected, Math.abs(output.length - expected) <= 2);
    }

    @Test
    public void keepsItsHistoryAcrossAPlaybackParameterDrain() throws Exception {
        short[] input = noise(IN_RATE / 4, 2, 4);
        int split = input.length / 4 * 2;
        short[] first = slice(input, 0, split);
        short[] second = slice(input, split, input.length);

        short[] reference = process(newProcessor(2), input, 2, new int[] {input.length / 2});

        OutputSampleRateAudioProcessor processor = newProcessor(2);
        short[] before = feed(processor, first);
        processor.queueEndOfStream();
        assertTrue(processor.isEnded());
        processor.onPlaybackParametersChanged();
        processor.flush();
        short[] after = feed(processor, second);

        assertArrayEquals(reference, concat(before, after));
    }

    @Test
    public void startsOverAfterASeekFlush() throws Exception {
        short[] input = noise(IN_RATE / 4, 2, 5);
        int split = input.length / 4 * 2;
        short[] first = slice(input, 0, split);
        short[] second = slice(input, split, input.length);

        OutputSampleRateAudioProcessor processor = newProcessor(2);
        feed(processor, first);
        processor.flush();
        short[] afterSeek = feed(processor, second);

        short[] fresh = feed(newProcessor(2), second);
        assertArrayEquals(fresh, afterSeek);
    }

    private static OutputSampleRateAudioProcessor newProcessor(int channels) throws Exception {
        OutputSampleRateAudioProcessor processor = new OutputSampleRateAudioProcessor(OUT_RATE);
        processor.configure(new AudioFormat(IN_RATE, channels, C.ENCODING_PCM_16BIT));
        processor.flush();
        return processor;
    }

    private static short[] process(OutputSampleRateAudioProcessor processor, short[] input, int channels, int[] chunkFrames) {
        short[] result = new short[0];
        int offset = 0;
        int chunk = 0;
        while (offset < input.length) {
            int end = Math.min(input.length, offset + chunkFrames[chunk % chunkFrames.length] * channels);
            result = concat(result, feed(processor, slice(input, offset, end)));
            offset = end;
            chunk++;
        }
        return result;
    }

    private static short[] feed(OutputSampleRateAudioProcessor processor, short[] samples) {
        ByteBuffer input = ByteBuffer.allocateDirect(samples.length * 2).order(ByteOrder.nativeOrder());
        for (short sample : samples) {
            input.putShort(sample);
        }
        input.flip();
        processor.queueInput(input);
        assertFalse(input.hasRemaining());
        ByteBuffer output = processor.getOutput();
        short[] result = new short[output.remaining() / 2];
        output.order(ByteOrder.nativeOrder()).asShortBuffer().get(result);
        return result;
    }

    private static short[] sine(double frequency, int rate, int frames, int channels, double amplitude) {
        short[] samples = new short[frames * channels];
        for (int n = 0; n < frames; n++) {
            short value = (short) Math.round(amplitude * Short.MAX_VALUE * Math.sin(2 * Math.PI * frequency * n / rate));
            for (int channel = 0; channel < channels; channel++) {
                samples[n * channels + channel] = value;
            }
        }
        return samples;
    }

    private static short[] noise(int frames, int channels, long seed) {
        Random random = new Random(seed);
        short[] samples = new short[frames * channels];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) (random.nextGaussian() * 6000);
        }
        return samples;
    }

    private static double amplitude(short[] mono, int rate, double frequency) {
        double sin = 0;
        double cos = 0;
        double windowSum = 0;
        for (int n = 0; n < mono.length; n++) {
            double window = 0.5 - 0.5 * Math.cos(2 * Math.PI * n / (mono.length - 1));
            double angle = 2 * Math.PI * frequency * n / rate;
            sin += mono[n] * window * Math.sin(angle);
            cos += mono[n] * window * Math.cos(angle);
            windowSum += window;
        }
        return 2 * Math.hypot(sin, cos) / windowSum;
    }

    private static short[] slice(short[] samples, int from, int to) {
        short[] result = new short[to - from];
        System.arraycopy(samples, from, result, 0, result.length);
        return result;
    }

    private static short[] concat(short[] a, short[] b) {
        short[] result = new short[a.length + b.length];
        System.arraycopy(a, 0, result, 0, a.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }
}
