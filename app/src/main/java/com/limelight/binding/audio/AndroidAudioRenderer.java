package com.limelight.binding.audio;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.audiofx.AudioEffect;
import android.os.Build;
import android.preference.PreferenceManager;

import com.limelight.LimeLog;
import com.limelight.binding.input.ControllerHandler;
import com.limelight.nvstream.av.audio.AudioRenderer;
import com.limelight.nvstream.jni.MoonBridge;

public class AndroidAudioRenderer implements AudioRenderer {

    private final Context context;
    private final AudioManager audioManager;
    private final boolean enableAudioFx;
    private final String audioHapticsOutputTarget;
    private final AudioHapticsController phoneAudioHapticsController;
    private final ControllerAudioHapticsController controllerAudioHapticsController;
    private final Object audioTrackLock = new Object();

    private final AudioManager.OnAudioFocusChangeListener audioFocusChangeListener =
            focusChange -> {
                switch (focusChange) {
                    case AudioManager.AUDIOFOCUS_GAIN:
                        audioFocusHeld = true;
                        LimeLog.info("Audio focus gained");
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS:
                        audioFocusHeld = false;
                        LimeLog.warning("Audio focus lost");
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                        LimeLog.info("Audio focus lost temporarily");
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                        LimeLog.info("Audio focus duck requested");
                        break;
                    default:
                        LimeLog.info("Audio focus changed: " + focusChange);
                        break;
                }
            };

    private AudioTrack track;
    private AudioFocusRequest audioFocusRequest;
    private volatile boolean audioFocusHeld;
    private volatile boolean backgrounded;

    public AndroidAudioRenderer(Context context, ControllerHandler controllerHandler, boolean enableAudioFx,
                                boolean enableAudioHaptics, int audioHapticsStrength,
                                String audioHapticsVoiceFilterMode,
                                String audioHapticsOutputTarget) {
        this.context = context;
        this.audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        this.enableAudioFx = enableAudioFx;
        this.audioHapticsOutputTarget = audioHapticsOutputTarget;
        this.phoneAudioHapticsController = new AudioHapticsController(context,
                enableAudioHaptics && "phone".equals(audioHapticsOutputTarget),
                audioHapticsStrength, audioHapticsVoiceFilterMode);
        this.controllerAudioHapticsController = new ControllerAudioHapticsController(controllerHandler,
                enableAudioHaptics && "controller".equals(audioHapticsOutputTarget),
                audioHapticsStrength, audioHapticsVoiceFilterMode);
    }

    private void requestStreamingAudioFocus() {
        if (audioManager == null || backgrounded || audioFocusHeld) {
            return;
        }

        int result;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (audioFocusRequest == null) {
                AudioAttributes focusAttributes = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(focusAttributes)
                        .setOnAudioFocusChangeListener(audioFocusChangeListener)
                        .build();
            }
            result = audioManager.requestAudioFocus(audioFocusRequest);
        }
        else {
            result = audioManager.requestAudioFocus(audioFocusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN);
        }

        audioFocusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (audioFocusHeld) {
            LimeLog.info("Audio focus request granted");
        }
        else {
            // Audio playback can still work if a vendor ROM rejects focus. Do not fail the stream.
            LimeLog.warning("Audio focus request was not granted: " + result);
        }
    }

    private void abandonStreamingAudioFocus() {
        if (audioManager == null || !audioFocusHeld) {
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null) {
            audioManager.abandonAudioFocusRequest(audioFocusRequest);
        }
        else {
            audioManager.abandonAudioFocus(audioFocusChangeListener);
        }
        audioFocusHeld = false;
        LimeLog.info("Audio focus abandoned");
    }

    private AudioTrack createAudioTrack(int channelConfig, int sampleRate, int bufferSize, boolean lowLatency) {
        AudioAttributes.Builder attributesBuilder = new AudioAttributes.Builder()
                // ZUI applies a substantially quieter volume curve to USAGE_GAME than
                // to normal media playback.  The stream carries all host audio (games,
                // music, video, and voice), so use the media curve while retaining the
                // explicit low-latency AudioTrack performance mode below.
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC);
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelConfig)
                .build();

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Use FLAG_LOW_LATENCY on L through N
            if (lowLatency) {
                attributesBuilder.setFlags(AudioAttributes.FLAG_LOW_LATENCY);
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioTrack.Builder trackBuilder = new AudioTrack.Builder()
                    .setAudioFormat(format)
                    .setAudioAttributes(attributesBuilder.build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufferSize);

            // Use PERFORMANCE_MODE_LOW_LATENCY on O and later
            if (lowLatency) {
                trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            }

            return trackBuilder.build();
        }
        else {
            return new AudioTrack(attributesBuilder.build(),
                    format,
                    bufferSize,
                    AudioTrack.MODE_STREAM,
                    AudioManager.AUDIO_SESSION_ID_GENERATE);
        }
    }

    @Override
    public int setup(MoonBridge.AudioConfiguration audioConfiguration, int sampleRate, int samplesPerFrame) {
        int channelConfig;
        int bytesPerFrame;

        switch (audioConfiguration.channelCount)
        {
            case 2:
                channelConfig = AudioFormat.CHANNEL_OUT_STEREO;
                break;
            case 4:
                channelConfig = AudioFormat.CHANNEL_OUT_QUAD;
                break;
            case 6:
                channelConfig = AudioFormat.CHANNEL_OUT_5POINT1;
                break;
            case 8:
                // AudioFormat.CHANNEL_OUT_7POINT1_SURROUND isn't available until Android 6.0,
                // yet the CHANNEL_OUT_SIDE_LEFT and CHANNEL_OUT_SIDE_RIGHT constants were added
                // in 5.0, so just hardcode the constant so we can work on Lollipop.
                channelConfig = 0x000018fc; // AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
                break;
            default:
                LimeLog.severe("Decoder returned unhandled channel count");
                return -1;
        }

        LimeLog.info("Audio channel config: "+String.format("0x%X", channelConfig));

        bytesPerFrame = audioConfiguration.channelCount * samplesPerFrame * 2;
        phoneAudioHapticsController.configure(audioConfiguration.channelCount, sampleRate);
        controllerAudioHapticsController.configure(audioConfiguration.channelCount, sampleRate);

        // We're not supposed to request less than the minimum
        // buffer size for our buffer, but it appears that we can
        // do this on many devices and it lowers audio latency.
        // We'll try the small buffer size first and if it fails,
        // use the recommended larger buffer size.

        for (int i = 0; i < 4; i++) {
            boolean lowLatency;
            int bufferSize;

            // We will try:
            // 1) Small buffer, low latency mode
            // 2) Large buffer, low latency mode
            // 3) Small buffer, standard mode
            // 4) Large buffer, standard mode

            switch (i) {
                case 0:
                case 1:
                    lowLatency = true;
                    break;
                case 2:
                case 3:
                    lowLatency = false;
                    break;
                default:
                    // Unreachable
                    throw new IllegalStateException();
            }

            switch (i) {
                case 0:
                case 2:
                    bufferSize = bytesPerFrame * 2;
                    break;

                case 1:
                case 3:
                    // Try the larger buffer size
                    bufferSize = Math.max(AudioTrack.getMinBufferSize(sampleRate,
                            channelConfig,
                            AudioFormat.ENCODING_PCM_16BIT),
                            bytesPerFrame * 2);

                    // Round to next frame
                    bufferSize = (((bufferSize + (bytesPerFrame - 1)) / bytesPerFrame) * bytesPerFrame);
                    break;
                default:
                    // Unreachable
                    throw new IllegalStateException();
            }

            // Skip low latency options if hardware sample rate doesn't match the content
            if (AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC) != sampleRate && lowLatency) {
                continue;
            }

            // Skip low latency options when using audio effects, since low latency mode
            // precludes the use of the audio effect pipeline (as of Android 13).
            if (enableAudioFx && lowLatency) {
                continue;
            }

            try {
                synchronized (audioTrackLock) {
                    track = createAudioTrack(channelConfig, sampleRate, bufferSize, lowLatency);
                    track.play();
                }

                // Successfully created working AudioTrack. We're done here.
                LimeLog.info("Audio track configuration: "+bufferSize+" "+lowLatency);
                break;
            } catch (Exception e) {
                // Try to release the AudioTrack if we got far enough
                e.printStackTrace();
                try {
                    synchronized (audioTrackLock) {
                        if (track != null) {
                            track.release();
                            track = null;
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        if (track == null) {
            // Couldn't create any audio track for playback
            return -2;
        }

        return 0;
    }

    @Override
    public void playDecodedAudio(short[] audioData) {
        synchronized (audioTrackLock) {
            if (backgrounded || track == null) {
                return;
            }

            phoneAudioHapticsController.onAudioFrame(audioData);
            controllerAudioHapticsController.onAudioFrame(audioData);
            if (PreferenceManager.getDefaultSharedPreferences(context).getBoolean("ax_audio_mute", false)) {
                return;
            }
            // Only queue up to 40 ms of pending audio data in addition to what AudioTrack is buffering for us.
            if (MoonBridge.getPendingAudioDuration() < 40) {
                // This will block until the write is completed. That can cause a backlog
                // of pending audio data, so we do the above check to be able to bound
                // latency at 40 ms in that situation.
                track.write(audioData, 0, audioData.length);
            }
            else {
                LimeLog.info("Too much pending audio data: " + MoonBridge.getPendingAudioDuration() + " ms");
            }
        }
    }

    @Override
    public void start() {
        requestStreamingAudioFocus();
        if (enableAudioFx) {
            // Open an audio effect control session to allow equalizers to apply audio effects
            Intent i = new Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
            i.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, track.getAudioSessionId());
            i.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.getPackageName());
            i.putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_GAME);
            context.sendBroadcast(i);
        }
    }

    @Override
    public void stop() {
        abandonStreamingAudioFocus();
        phoneAudioHapticsController.stop();
        controllerAudioHapticsController.stop();
        if (enableAudioFx) {
            // Close our audio effect control session when we're stopping
            Intent i = new Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
            i.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, track.getAudioSessionId());
            i.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.getPackageName());
            context.sendBroadcast(i);
        }
    }

    @Override
    public void cleanup() {
        abandonStreamingAudioFocus();
        phoneAudioHapticsController.stop();
        controllerAudioHapticsController.stop();
        synchronized (audioTrackLock) {
            if (track != null) {
                // Immediately drop all pending data
                track.pause();
                track.flush();
                track.release();
                track = null;
            }
        }
    }

    public void setBackgrounded(boolean backgrounded) {
        synchronized (audioTrackLock) {
            if (this.backgrounded == backgrounded) {
                return;
            }

            this.backgrounded = backgrounded;
            if (track != null) {
                if (backgrounded) {
                    // Do not leave an empty AudioTrack running while the retained network
                    // session is in the background. Some vendor ROMs classify that as
                    // unauthorized background playback and keep it attenuated on resume.
                    track.pause();
                    track.flush();
                }
                else {
                    // Resume from a clean queue so stale underrun state cannot strand audio.
                    track.flush();
                    track.play();
                }
            }
        }

        if (backgrounded) {
            abandonStreamingAudioFocus();
        }
        else {
            requestStreamingAudioFocus();
        }
    }

    public void refreshAudioFocus() {
        requestStreamingAudioFocus();
    }

    public void updateAudioHapticsSettings(boolean enabled, int strengthPercent,
                                           String voiceFilterMode, String outputTarget) {
        String resolvedTarget = outputTarget != null ? outputTarget : audioHapticsOutputTarget;
        phoneAudioHapticsController.setSettings(enabled && "phone".equals(resolvedTarget),
                strengthPercent, voiceFilterMode);
        controllerAudioHapticsController.setSettings(enabled && "controller".equals(resolvedTarget),
                strengthPercent, voiceFilterMode);
    }

    public boolean hasRecentPhoneAudioHapticsOutput() {
        return phoneAudioHapticsController.hasRecentOutput();
    }
}
