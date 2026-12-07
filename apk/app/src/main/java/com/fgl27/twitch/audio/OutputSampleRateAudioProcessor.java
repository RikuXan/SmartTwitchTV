package com.fgl27.twitch.audio;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.audio.AudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

public final class OutputSampleRateAudioProcessor implements AudioProcessor {

    static final int HALF_TAPS = 32;
    private static final int TAPS = 2 * HALF_TAPS;
    private static final double PASSBAND = 0.92;
    private static final double KAISER_BETA = 8.0;
    private static final int MAX_PHASES = 1024;

    private final int outputSampleRate;

    private AudioFormat pendingInputFormat = AudioFormat.NOT_SET;
    private AudioFormat inputFormat = AudioFormat.NOT_SET;
    private boolean pendingRecreation;

    private int phases;
    private int step;
    private float[] coefficients;

    private float[] history = new float[0];
    private int historyFrames;
    private int center;
    private int phase;

    private ByteBuffer processBuffer = EMPTY_BUFFER;
    private ByteBuffer outputBuffer = EMPTY_BUFFER;

    private boolean inputEnded;
    private boolean parameterChangeDrain;

    public OutputSampleRateAudioProcessor(int outputSampleRate) {
        this.outputSampleRate = outputSampleRate;
    }

    public void onPlaybackParametersChanged() {
        if (inputEnded) {
            parameterChangeDrain = true;
        }
    }

    @Override
    public AudioFormat configure(AudioFormat inputAudioFormat) throws UnhandledAudioFormatException {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw new UnhandledAudioFormatException(inputAudioFormat);
        }
        if (inputAudioFormat.sampleRate != pendingInputFormat.sampleRate
                || inputAudioFormat.channelCount != pendingInputFormat.channelCount) {
            pendingRecreation = true;
        }
        pendingInputFormat = inputAudioFormat;
        if (!converts(inputAudioFormat.sampleRate)) {
            return inputAudioFormat;
        }
        return new AudioFormat(outputSampleRate, inputAudioFormat.channelCount, C.ENCODING_PCM_16BIT);
    }

    @Override
    public boolean isActive() {
        return pendingInputFormat.sampleRate != Format.NO_VALUE && converts(pendingInputFormat.sampleRate);
    }

    private boolean converts(int inputSampleRate) {
        return inputSampleRate != outputSampleRate
                && outputSampleRate / gcd(inputSampleRate, outputSampleRate) <= MAX_PHASES;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        if (!inputBuffer.hasRemaining() || coefficients == null) {
            return;
        }
        int channels = inputFormat.channelCount;
        int frames = inputBuffer.remaining() / inputFormat.bytesPerFrame;
        if (frames == 0) {
            return;
        }

        ensureHistoryCapacity(historyFrames + frames);
        ByteBuffer samples = inputBuffer.duplicate().order(ByteOrder.nativeOrder());
        int write = historyFrames * channels;
        for (int i = 0; i < frames * channels; i++) {
            history[write + i] = samples.getShort();
        }
        historyFrames += frames;
        inputBuffer.position(inputBuffer.position() + frames * inputFormat.bytesPerFrame);

        int maxOutputFrames = (int) ((long) historyFrames * phases / step) + 2;
        processBuffer = ensureCapacity(processBuffer, maxOutputFrames * channels * 2);
        processBuffer.clear();

        while (center + HALF_TAPS < historyFrames) {
            int coefficientBase = phase * TAPS;
            int firstSample = (center - HALF_TAPS + 1) * channels;
            for (int channel = 0; channel < channels; channel++) {
                double sum = 0;
                int sample = firstSample + channel;
                for (int tap = 0; tap < TAPS; tap++) {
                    sum += coefficients[coefficientBase + tap] * history[sample];
                    sample += channels;
                }
                processBuffer.putShort(toPcm16(sum));
            }
            phase += step;
            center += phase / phases;
            phase %= phases;
        }

        dropConsumedHistory();

        processBuffer.flip();
        if (processBuffer.hasRemaining()) {
            outputBuffer = processBuffer;
        }
    }

    @Override
    public void queueEndOfStream() {
        inputEnded = true;
    }

    @Override
    public ByteBuffer getOutput() {
        ByteBuffer output = outputBuffer;
        outputBuffer = EMPTY_BUFFER;
        return output;
    }

    @Override
    public boolean isEnded() {
        return inputEnded && outputBuffer == EMPTY_BUFFER;
    }

    @Override
    public long getDurationAfterProcessorApplied(long durationUs) {
        return durationUs;
    }

    @Override
    public void flush() {
        if (isActive()) {
            if (pendingRecreation || coefficients == null) {
                inputFormat = pendingInputFormat;
                buildFilter(inputFormat.sampleRate);
                resetHistory();
                pendingRecreation = false;
            } else if (!parameterChangeDrain) {
                //Only a seek reaches flush() without a preceding queueEndOfStream(), a rate change must keep its history
                resetHistory();
            }
        } else {
            inputFormat = pendingInputFormat;
            coefficients = null;
        }
        outputBuffer = EMPTY_BUFFER;
        inputEnded = false;
        parameterChangeDrain = false;
    }

    @Override
    public void reset() {
        pendingInputFormat = AudioFormat.NOT_SET;
        inputFormat = AudioFormat.NOT_SET;
        pendingRecreation = false;
        coefficients = null;
        history = new float[0];
        historyFrames = 0;
        center = 0;
        phase = 0;
        processBuffer = EMPTY_BUFFER;
        outputBuffer = EMPTY_BUFFER;
        inputEnded = false;
        parameterChangeDrain = false;
    }

    private void buildFilter(int inputSampleRate) {
        int divisor = gcd(inputSampleRate, outputSampleRate);
        phases = outputSampleRate / divisor;
        step = inputSampleRate / divisor;
        double cutoff = PASSBAND * Math.min(1.0, (double) outputSampleRate / inputSampleRate);
        double windowNorm = besselI0(KAISER_BETA);

        coefficients = new float[phases * TAPS];
        double[] taps = new double[TAPS];
        for (int p = 0; p < phases; p++) {
            double fraction = (double) p / phases;
            double sum = 0;
            for (int tap = 0; tap < TAPS; tap++) {
                double x = tap - HALF_TAPS + 1 - fraction;
                double r = x / HALF_TAPS;
                double window = besselI0(KAISER_BETA * Math.sqrt(Math.max(0, 1 - r * r))) / windowNorm;
                taps[tap] = cutoff * sinc(cutoff * x) * window;
                sum += taps[tap];
            }
            for (int tap = 0; tap < TAPS; tap++) {
                coefficients[p * TAPS + tap] = (float) (taps[tap] / sum);
            }
        }
    }

    private void resetHistory() {
        historyFrames = 0;
        ensureHistoryCapacity(HALF_TAPS);
        historyFrames = HALF_TAPS - 1;
        Arrays.fill(history, 0, historyFrames * inputFormat.channelCount, 0f);
        center = HALF_TAPS - 1;
        phase = 0;
    }

    private void dropConsumedHistory() {
        int channels = inputFormat.channelCount;
        int firstNeeded = center - HALF_TAPS + 1;
        if (firstNeeded <= 0) {
            return;
        }
        int keep = historyFrames - firstNeeded;
        System.arraycopy(history, firstNeeded * channels, history, 0, keep * channels);
        historyFrames = keep;
        center -= firstNeeded;
    }

    private void ensureHistoryCapacity(int frames) {
        int needed = frames * inputFormat.channelCount;
        if (history.length < needed) {
            float[] grown = new float[Math.max(needed, history.length * 2)];
            System.arraycopy(history, 0, grown, 0, historyFrames * inputFormat.channelCount);
            history = grown;
        }
    }

    private static short toPcm16(double value) {
        long rounded = Math.round(value);
        if (rounded > Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        if (rounded < Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        return (short) rounded;
    }

    private static double sinc(double x) {
        if (x == 0) {
            return 1;
        }
        double px = Math.PI * x;
        return Math.sin(px) / px;
    }

    private static double besselI0(double x) {
        double sum = 1;
        double term = 1;
        double halfX = x / 2;
        for (int k = 1; k < 50; k++) {
            term *= (halfX / k) * (halfX / k);
            sum += term;
            if (term < sum * 1e-12) {
                break;
            }
        }
        return sum;
    }

    private static int gcd(int a, int b) {
        while (b != 0) {
            int t = a % b;
            a = b;
            b = t;
        }
        return a;
    }

    private static ByteBuffer ensureCapacity(ByteBuffer buffer, int capacityBytes) {
        if (buffer.capacity() < capacityBytes) {
            return ByteBuffer.allocateDirect(capacityBytes).order(ByteOrder.nativeOrder());
        }
        return buffer;
    }
}
