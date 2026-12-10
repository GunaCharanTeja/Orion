package com.orion.emu.xenvironment.components;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.orion.emu.xenvironment.EnvironmentComponent;

import java.io.File;
import java.io.FileDescriptor;
import java.util.function.BooleanSupplier;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The phone's microphone as a PulseAudio source, so that a game sees a Windows recording device (voice chat).
 *
 * PulseAudio's module-pipe-source makes a FIFO and offers what is written into it as a source. This reads the
 * microphone with AudioRecord and writes it there in 20 ms pieces (below PIPE_BUF, so every write is whole). The FIFO
 * is opened non-blocking: when nothing in the container records, the pipe is full and the piece is dropped, so nothing
 * waits and nothing piles up. The microphone is only open while a program of the game records from it, and let go
 * whenever the app is in the background or the player has muted it.
 */
public class MicrophoneComponent extends EnvironmentComponent {
    private static final String TAG = "MicrophoneComponent";

    /** Must match the module arguments PulseAudioComponent writes. */
    public static final int SAMPLE_RATE = 48000;

    private static final int CHUNK_BYTES = SAMPLE_RATE / 50 * 2; // 20 ms of mono s16le
    // a cold start of PulseAudio on a loaded phone takes well over ten seconds
    private static final long FIFO_WAIT_MS = 60_000;

    // voice communication first: echo cancelling and noise suppression where the phone has them
    private static final int[] SOURCES = {
        MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT
    };

    private static final long WATCH_MS = 1_000;

    private final File fifo;
    /** Tells whether some program of the game records from the microphone. */
    private final BooleanSupplier recorded;
    /** A program of the game records right now: only then is the phone's microphone opened (the green dot of Android). */
    private volatile boolean recording;
    /** Set once a program has recorded: only then does the game take the microphone as an input worth a switch. */
    private volatile boolean used;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final AtomicBoolean muted = new AtomicBoolean(false);
    private volatile Thread worker;

    public MicrophoneComponent(File fifo, BooleanSupplier recorded) {
        this.fifo = fifo;
        this.recorded = recorded;
    }

    public static boolean allowed(Context context) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) return;
        paused.set(false);
        Thread thread = new Thread(this::capture, "Orion-Microphone");
        thread.setDaemon(true);
        worker = thread;
        thread.start();
        Thread watch = new Thread(this::watch, "Orion-MicrophoneWatch");
        watch.setDaemon(true);
        watch.start();
    }

    /** Asks every second whether a program of the game records: a game that never does never gets the microphone. */
    private void watch() {
        try {
            while (running.get()) {
                Thread.sleep(WATCH_MS);
                recording = recorded.getAsBoolean();
                if (recording) used = true;
            }
        } catch (InterruptedException ignored) {
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) return;
        Thread thread = worker;
        worker = null;
        if (thread == null) return;
        thread.interrupt();
        try {
            thread.join(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Lets the microphone go while the app is in the background. */
    public void pause() {
        paused.set(true);
    }

    public void resume() {
        paused.set(false);
    }

    /** The player's own switch: while muted the microphone is let go and the game hears silence. */
    public void setMuted(boolean on) {
        muted.set(on);
    }

    /** Whether there is something to switch: the capture is alive and a program of the game has recorded from it. */
    public boolean isUsed() {
        return running.get() && used;
    }

    public boolean isMuted() {
        return muted.get();
    }

    private void capture() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        if (!allowed(environment.getContext())) {
            Log.w(TAG, "no permission to record, the microphone stays off");
            running.set(false);
            return;
        }
        FileDescriptor pipe = open();
        if (pipe == null) {
            running.set(false);
            return;
        }
        AudioRecord recorder = null;
        byte[] chunk = new byte[CHUNK_BYTES];
        try {
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                if (paused.get() || muted.get() || !recording) {
                    recorder = release(recorder);
                    Thread.sleep(150);
                    continue;
                }
                if (recorder == null) {
                    recorder = record();
                    if (recorder == null) {
                        // somebody else may hold it; wait instead of spinning
                        Thread.sleep(1000);
                        continue;
                    }
                }
                int read = recorder.read(chunk, 0, CHUNK_BYTES);
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE || read == AudioRecord.ERROR_DEAD_OBJECT) {
                        // a microphone that was unplugged: start again
                        recorder = release(recorder);
                        Thread.sleep(250);
                    }
                    continue;
                }
                write(pipe, chunk, read);
            }
        } catch (InterruptedException ignored) {
        } catch (Throwable t) {
            Log.e(TAG, "the microphone stopped", t);
        } finally {
            release(recorder);
            try {
                Os.close(pipe);
            } catch (ErrnoException ignored) {
            }
            running.set(false);
        }
    }

    /** PulseAudio makes the FIFO when its module starts; opening the write end waits for that. */
    private FileDescriptor open() {
        long until = System.currentTimeMillis() + FIFO_WAIT_MS;
        while (running.get() && System.currentTimeMillis() < until) {
            if (fifo.exists()) {
                try {
                    return Os.open(fifo.getAbsolutePath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.ENXIO && e.errno != OsConstants.ENOENT) {
                        Log.e(TAG, "the microphone pipe cannot be opened: " + e.getMessage());
                        return null;
                    }
                }
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        Log.w(TAG, "PulseAudio made no microphone pipe: " + fifo);
        return null;
    }

    /** A full pipe (nothing records) drops the piece. */
    private void write(FileDescriptor pipe, byte[] bytes, int length) throws ErrnoException {
        int done = 0;
        while (done < length) {
            try {
                int n = Os.write(pipe, bytes, done, length - done);
                if (n <= 0) return;
                done += n;
            } catch (ErrnoException e) {
                if (e.errno == OsConstants.EAGAIN) return;
                if (e.errno != OsConstants.EINTR) throw e;
            } catch (java.io.InterruptedIOException e) {
                return;
            }
        }
    }

    private AudioRecord record() {
        int least = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(least > 0 ? least : 0, CHUNK_BYTES * 4);
        for (int source : SOURCES) {
            AudioRecord recorder = null;
            try {
                recorder = new AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size);
                if (recorder.getState() == AudioRecord.STATE_INITIALIZED) {
                    recorder.startRecording();
                    if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) return recorder;
                }
            } catch (SecurityException e) {
                release(recorder);
                return null;
            } catch (Exception e) {
                Log.d(TAG, "microphone source " + source + " unavailable: " + e.getMessage());
            }
            release(recorder);
        }
        return null;
    }

    private static AudioRecord release(AudioRecord recorder) {
        if (recorder == null) return null;
        try {
            if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) recorder.stop();
        } catch (Exception ignored) {
        }
        try {
            recorder.release();
        } catch (Exception ignored) {
        }
        return null;
    }
}
