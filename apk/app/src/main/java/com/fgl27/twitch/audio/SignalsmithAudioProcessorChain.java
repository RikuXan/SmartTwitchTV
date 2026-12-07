package com.fgl27.twitch.audio;

import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.AudioProcessorChain;
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor;

public final class SignalsmithAudioProcessorChain implements AudioProcessorChain {

    //Any other AudioTrack rate makes the Shield renegotiate HDMI, which silences all audio for ~1.5 s
    static final int OUTPUT_SAMPLE_RATE_HZ = 48_000;

    private final SilenceSkippingAudioProcessor silenceSkippingAudioProcessor;
    private final SignalsmithAudioProcessor signalsmithAudioProcessor;
    private final OutputSampleRateAudioProcessor outputSampleRateAudioProcessor;
    private final AudioProcessor[] audioProcessors;

    public SignalsmithAudioProcessorChain() {
        silenceSkippingAudioProcessor = new SilenceSkippingAudioProcessor();
        signalsmithAudioProcessor = new SignalsmithAudioProcessor();
        outputSampleRateAudioProcessor = new OutputSampleRateAudioProcessor(OUTPUT_SAMPLE_RATE_HZ);
        audioProcessors = new AudioProcessor[] {
            silenceSkippingAudioProcessor,
            signalsmithAudioProcessor,
            outputSampleRateAudioProcessor
        };
    }

    @Override
    public AudioProcessor[] getAudioProcessors() {
        return audioProcessors;
    }

    @Override
    public PlaybackParameters applyPlaybackParameters(PlaybackParameters playbackParameters) {
        signalsmithAudioProcessor.setSpeed(playbackParameters.speed);
        outputSampleRateAudioProcessor.onPlaybackParametersChanged();
        return playbackParameters;
    }

    @Override
    public boolean applySkipSilenceEnabled(boolean skipSilenceEnabled) {
        silenceSkippingAudioProcessor.setEnabled(skipSilenceEnabled);
        return skipSilenceEnabled;
    }

    @Override
    public long getMediaDuration(long playoutDuration) {
        return signalsmithAudioProcessor.isActive()
                ? signalsmithAudioProcessor.getMediaDuration(playoutDuration)
                : playoutDuration;
    }

    @Override
    public long getSkippedOutputFrameCount() {
        return silenceSkippingAudioProcessor.getSkippedFrames();
    }
}
