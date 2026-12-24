package dev.milesarch.rustermux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.util.JsonWriter;
import android.util.SparseArray;

import dev.milesarch.rustermux.api.TermuxApiReceiver;
import dev.milesarch.rustermux.api.util.ResultReturner;

import java.io.IOException;

public class VolumeAPI {
    private static final int STREAM_UNKNOWN = -1;

    // string representations for each of the available audio streams
    private static final SparseArray<String> streamMap = new SparseArray<>();
    static {
        streamMap.append(AudioManager.STREAM_ALARM,         "alarm");
        streamMap.append(AudioManager.STREAM_MUSIC,         "music");
        streamMap.append(AudioManager.STREAM_NOTIFICATION,  "notification");
        streamMap.append(AudioManager.STREAM_RING,          "ring");
        streamMap.append(AudioManager.STREAM_SYSTEM,        "system");
        streamMap.append(AudioManager.STREAM_VOICE_CALL,    "call");
    }

    public static void onReceive(TermuxApiReceiver receiver, Context context, Intent intent) {
        AudioManager audioManager = context.getSystemService(AudioManager.class);
        if (audioManager == null) {
            ResultReturner.returnError(receiver, intent, "Audio service unavailable");
            return;
        }
        if ("set-volume".equals(intent.getAction())) {
            String streamName = intent.getStringExtra("stream");
            int stream = getAudioStream(streamName);
            if (stream == STREAM_UNKNOWN) {
                ResultReturner.returnTextError(receiver, intent, "ERROR: Unknown stream: " + streamName);
                return;
            }
            ResultReturner.returnData(receiver, intent, out -> {
                try {
                    setStreamVolume(intent, audioManager, stream);
                } catch (SecurityException exception) {
                    out.println("ERROR: Android denied changing volume");
                    throw exception;
                }
            });
        } else {
            ResultReturner.returnData(receiver, intent, new ResultReturner.ResultJsonWriter() {
                @Override
                public void writeJson(JsonWriter out) throws IOException {
                    getStreamsInfo(audioManager, out);
                }
            });
        }
    }

    /**
     * Set volume for the specified audio stream
     */
    private static void setStreamVolume(Intent intent, AudioManager audioManager, int stream) {
        int volume = intent.getIntExtra("volume", audioManager.getStreamVolume(stream));
        int maxVolume = audioManager.getStreamMaxVolume(stream);

        if (volume <= 0) {
            volume = 0;
        } else if (volume >= maxVolume) {
            volume = maxVolume;
        }
        audioManager.setStreamVolume(stream, volume, 0);
    }

    /**
     * Get info for all streams
     */
    private static void getStreamsInfo(AudioManager audioManager, JsonWriter out) throws IOException {
        out.beginArray();

        for (int j = 0; j < streamMap.size(); ++j) {
            int stream = streamMap.keyAt(j);
            getStreamInfo(audioManager, out, stream);
        }
        out.endArray();
    }

    /**
     * Get info for specific stream
     */
    private static void getStreamInfo(AudioManager audioManager, JsonWriter out, int stream) throws IOException {
        out.beginObject();

        out.name("stream").value(streamMap.get(stream));
        out.name("volume").value(audioManager.getStreamVolume(stream));
        out.name("max_volume").value(audioManager.getStreamMaxVolume(stream));

        out.endObject();
    }

    /**
     * Get proper audio stream based on String type
     */
    private static int getAudioStream(String type) {
        switch (type == null ? "" : type) {
            case "alarm":           return AudioManager.STREAM_ALARM;
            case "call":            return AudioManager.STREAM_VOICE_CALL;
            case "notification":    return AudioManager.STREAM_NOTIFICATION;
            case "ring":            return AudioManager.STREAM_RING;
            case "system":          return AudioManager.STREAM_SYSTEM;
            case "music":           return AudioManager.STREAM_MUSIC;
            default:                return STREAM_UNKNOWN;
        }
    }
}
