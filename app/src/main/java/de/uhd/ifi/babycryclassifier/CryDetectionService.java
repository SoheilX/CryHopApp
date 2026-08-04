package de.uhd.ifi.babycryclassifier;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/**
 * CryDetectionService — continuously listens to the microphone.
 * Detection strategy:
 *   1. ML gate      — binary CryDetector TFLite model (3 consecutive passes required)
 *   2. Voting window — once cry confirmed, classifies every 5 seconds
 *                      for 30 seconds, votes on the most frequent result
 * The full 30-second window is also saved as a WAV file (16kHz) and linked
 * to the CryRecord via updateAudioPath(), matching the manual record button's format.
 */
public class CryDetectionService extends Service {

    /** Added to ACTION_CRY_RESULT broadcasts so HomeFragment can distinguish
     *  a live interim vote (during the 30s window) from the final winner. */
    public static final String EXTRA_IS_FINAL     = "is_final";
    public static final String EXTRA_SECONDS_LEFT = "seconds_left";

    /** Sent as the Intent action when the manual record button should trigger
     *  an immediate 30s voting window, bypassing the ML cry/no-cry gate.
     *  Runs through this foreground service so recording survives the app
     *  losing foreground state (e.g. user presses Home). */
    public static final String ACTION_MANUAL_TRIGGER = "de.uhd.ifi.babycryclassifier.MANUAL_TRIGGER";

    private static final String CHANNEL_ID          = "CryDetectionChannel";
    private static final int    NOTIF_ID             = 1;

    private static final int    CLIP_SECONDS         = 3;
    private static final int RECORD_SAMPLE_RATE = 48_000;  // what hardware actually uses
    private static final int MODEL_SAMPLE_RATE  = 16_000;  // what model expects
    private static final int CLIP_SAMPLES       = MODEL_SAMPLE_RATE * CLIP_SECONDS; // 16000 * 3 = 48000 samples at 16kH
    //private static final double ENERGY_THRESHOLD     = 500;
    //private static final int    REQUIRED_LOUD_CHUNKS = 2;
    private static final int    ML_CHECK_INTERVAL    = 1;

    private static final int    VOTING_WINDOW_MS     = 30_000;
    private static final int    VOTING_INTERVAL_MS   = 5_000;

    // ── Normalization constants
    // Target RMS level:  matches approximate RMS of Dunstan training clips.
    // If mic clips are too quiet/loud this brings them to the same level.
    private static final double TARGET_RMS           = 1500.0;
    // Pre-emphasis coefficient:  boosts high frequencies suppressed by mic.
    // Standard value used in speech/audio processing (0.95–0.97).
    private static final float  PRE_EMPHASIS         = 0.97f;

    private AudioRecord      audioRecord;
    private volatile boolean isListening   = false;
    private volatile boolean isVoting      = false;  // true during voting window AND the post-result cooldown
    private volatile boolean isVotingActive = false; // true ONLY while a voting window is actually running

    // Ring buffer holds 48kHz samples
    private final short[] ringBuffer = new short[CLIP_SAMPLES * 3]; // 144000 samples at 48kHz
    private int     ringIndex        = 0;
    private boolean ringFilled       = false;
    //private int     loudChunkCounter = 0;
    private int     mlCheckCounter   = 0;
    private static final int REQUIRED_ML_PASSES = 3;
    private int mlPassCounter = 0;

    private CryDetector           cryDetector;
    private PowerManager.WakeLock wakeLock;

    // Accumulates the FULL voting-window audio (48kHz) for saving to disk.
    // Separate from ringBuffer, which only ever holds a short rolling snapshot.
    private final java.util.List<short[]> fullClipChunks = new java.util.ArrayList<>();
    private volatile boolean isAccumulating = false;

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification("Listening for baby crying…"));
        acquireWakeLock();

        try {
            cryDetector = new CryDetector(this);
        } catch (Exception e) {
            android.util.Log.w("CryDetection", "Binary model not found", e);
            cryDetector = null;
        }

        startListening();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopListening();
        releaseWakeLock();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_MANUAL_TRIGGER.equals(intent.getAction())) {
            // Manual triggers only need to avoid overlapping an ACTUALLY-running
            // voting window — they deliberately bypass the post-result cooldown
            // that exists only to stop the automatic ML gate from immediately
            // re-firing on the tail of the same cry.
            if (!isVotingActive) {
                new Thread(() -> {
                    // Wait until the ring buffer has at least one full 3s
                    // snapshot of real audio before starting the voting window
                    // (it may have just been created and still be empty).
                    long waitStart = System.currentTimeMillis();
                    while (!ringFilled && ringIndex < CLIP_SAMPLES
                            && System.currentTimeMillis() - waitStart < 5000) {
                        try { Thread.sleep(50); } catch (InterruptedException ignored) {}
                    }
                    isVoting = true;
                    isVotingActive = true;
                    isAccumulating = true;
                    synchronized (fullClipChunks) { fullClipChunks.clear(); }
                    mlCheckCounter = 0;
                    short[] firstClip = drainRingBuffer();
                    startVotingWindow(firstClip, true);
                }, "manual-trigger-thread").start();
            } else {
                android.util.Log.w("CryDetection", "Manual trigger ignored — voting window already running");
            }
        }
        return START_STICKY;
    }

    @Nullable @Override
    public IBinder onBind(Intent intent) { return null; }

    // Wake lock

    private void acquireWakeLock() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "BabyCryClassifier::DetectionWakeLock");
            wakeLock.acquire();
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            wakeLock = null;
        }
    }

    // Detection loop

    private void startListening() {
        if (ActivityCompat.checkSelfPermission(this,
                android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            stopSelf();
            return;
        }

        int bufferSize = AudioRecord.getMinBufferSize(RECORD_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);

        audioRecord = new AudioRecord(MediaRecorder.AudioSource.MIC,
                RECORD_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, bufferSize);
        android.util.Log.d("SampleRate", "Requested: " + RECORD_SAMPLE_RATE
                + " State: " + audioRecord.getState()
                + " Actual format: " + audioRecord.getAudioFormat()
                + " Actual channel: " + audioRecord.getChannelCount()
                + " Actual rate: " + audioRecord.getSampleRate());

        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            stopSelf();
            return;
        }

        ringIndex        = 0;
        ringFilled       = false;
        //loudChunkCounter = 0;
        mlCheckCounter   = 0;
        isVoting         = false;

        isListening = true;
        audioRecord.startRecording();
        updateNotification("Listening for baby crying…");

        //Recording thread — runs the whole time including during voting
        new Thread(() -> {
            short[] buffer = new short[bufferSize];
            while (isListening) {
                int read = audioRecord.read(buffer, 0, buffer.length);
                if (read <= 0) continue;
                writeToRingBuffer(buffer, read);  // always keep ring buffer fresh

                if (isAccumulating) {
                    short[] chunk = new short[read];
                    System.arraycopy(buffer, 0, chunk, 0, read);
                    synchronized (fullClipChunks) {
                        fullClipChunks.add(chunk);
                    }
                }

                if (isVoting) continue;  // skip gate checks during voting window

                // Gate 1: energy
               /* double rms = computeRMS(buffer, read);
                if (rms > ENERGY_THRESHOLD) {
                    loudChunkCounter++;
                    android.util.Log.d("CryDetection",
                            "Loud chunk: " + loudChunkCounter + " RMS: " + rms);
                } else {
                    loudChunkCounter = 0;
                    mlCheckCounter   = 0;
                }

                if (loudChunkCounter < REQUIRED_LOUD_CHUNKS) continue;
                */

                // Gate 2: ML binary model
                if (mlCheckCounter % ML_CHECK_INTERVAL != 0) continue;

                short[] clip = drainRingBuffer();

                if (cryDetector != null) {
                    //float   prob  = cryDetector.crySoftmax(clip);
                    //boolean isCry = cryDetector.isCry(clip);

                    float prob = cryDetector.crySoftmax(clip);
                    android.util.Log.d("CryDetector", "cry prob: " + prob + " threshold: 0.4");
                    boolean isCry = cryDetector.isCry(clip);

                    android.util.Log.d("CryDetection",
                            "ML prob: " + prob + " isCry: " + isCry);
                    if (!isCry) {
                        mlPassCounter = 0;
                        continue;
                    }
                    mlPassCounter++;
                    if (mlPassCounter < REQUIRED_ML_PASSES) continue;
                    mlPassCounter = 0;
                    // Both gates passed consistently → classify
                    android.util.Log.d("CryDetection", "ML PASSED — starting voting window");
                }

                // Both gates passed — start voting window on separate thread
                // Set isVoting so recording thread keeps filling ring buffer
                // but skips gate checks
                isVoting = true;
                isVotingActive = true;
                isAccumulating = true;
                synchronized (fullClipChunks) { fullClipChunks.clear(); }
                //loudChunkCounter = 0;
                mlCheckCounter   = 0;
                final short[] firstClip = clip;
                new Thread(() -> startVotingWindow(firstClip, false), "voting-thread").start();
            }
        }, "recording-thread").start();
    }

    private void stopListening() {
        isListening = false;
        isVoting    = false;
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (IllegalStateException ignored) {}
            audioRecord.release();
            audioRecord = null;
        }
    }
    private static short[] downsampleTo16k(short[] input48k) {
        short[] out = new short[input48k.length / 3];
        for (int i = 0; i < out.length; i++) {
            int sum = input48k[i * 3];
            if (i * 3 + 1 < input48k.length) sum += input48k[i * 3 + 1];
            if (i * 3 + 2 < input48k.length) sum += input48k[i * 3 + 2];
            out[i] = (short)(sum / 3);
        }
        return out;
    }
    // ── Normalization

    /**
     * RMS normalization — scales the clip so its RMS energy matches TARGET_RMS.
     * This compensates for the mic being quieter or louder than the training data.
     */
    public static short[] rmsNormalize(short[] clip) {
        double rms = computeRMS(clip, clip.length);
        if (rms < 1.0) return clip;  // silence — don't amplify noise

        double gain = TARGET_RMS / rms;
        // Cap gain to avoid over-amplifying very quiet non-cry sounds
        gain = Math.min(gain, 10.0);

        short[] out = new short[clip.length];
        for (int i = 0; i < clip.length; i++) {
            out[i] = (short) Math.max(Short.MIN_VALUE,
                    Math.min(Short.MAX_VALUE, (long)(clip[i] * gain)));
        }
        android.util.Log.d("Normalization", "RMS: " + rms + " gain: " + gain);
        return out;
    }

    /**
     * Pre-emphasis filter — boosts high frequencies that the mic tends to suppress.
     * y[n] = x[n] - PRE_EMPHASIS * x[n-1]
     * Standard in speech/audio processing to compensate for mic roll-off.
     */
    public static short[] preEmphasis(short[] clip) {
        short[] out = new short[clip.length];
        out[0] = clip[0];
        for (int i = 1; i < clip.length; i++) {
            float val = clip[i] - PRE_EMPHASIS * clip[i - 1];
            out[i] = (short) Math.max(Short.MIN_VALUE,
                    Math.min(Short.MAX_VALUE, val));
        }
        return out;
    }

    // ── Full-window audio accumulation (for saving the entire 30s capture)

    /** Flattens the list of raw 48kHz chunks collected during the voting window into one array. */
    private short[] flattenAccumulatedChunks() {
        synchronized (fullClipChunks) {
            int total = 0;
            for (short[] c : fullClipChunks) total += c.length;
            short[] out = new short[total];
            int pos = 0;
            for (short[] c : fullClipChunks) {
                System.arraycopy(c, 0, out, pos, c.length);
                pos += c.length;
            }
            fullClipChunks.clear();
            return out;
        }
    }

    /**
     * Saves a 16-bit PCM short[] as a WAV file in internal storage.
     * Mirrors HomeFragment.saveAudioToFile() so both recording paths
     * produce identically-formatted files.
     * Returns the absolute file path, or null if saving failed.
     */
    private String saveAudioToFile(short[] pcm, long timestamp) {
        File dir = new File(getFilesDir(), "cry_recordings");
        if (!dir.exists() && !dir.mkdirs()) return null;

        File file = new File(dir, "cry_" + timestamp + ".wav");
        int dataSize   = pcm.length * 2;          // 2 bytes per short
        int headerSize = 44;
        int totalSize  = headerSize + dataSize;

        try (FileOutputStream fos = new FileOutputStream(file)) {
            ByteBuffer header = ByteBuffer.allocate(headerSize).order(ByteOrder.LITTLE_ENDIAN);
            header.put(new byte[]{'R','I','F','F'});
            header.putInt(totalSize - 8);
            header.put(new byte[]{'W','A','V','E'});
            header.put(new byte[]{'f','m','t',' '});
            header.putInt(16);
            header.putShort((short) 1);  // PCM format
            header.putShort((short) 1);  // mono
            header.putInt(MODEL_SAMPLE_RATE);
            header.putInt(MODEL_SAMPLE_RATE * 2); // byte rate
            header.putShort((short) 2);  // block align
            header.putShort((short) 16); // bits per sample
            header.put(new byte[]{'d','a','t','a'});
            header.putInt(dataSize);
            fos.write(header.array());

            ByteBuffer samples = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN);
            for (short s : pcm) samples.putShort(s);
            fos.write(samples.array());

            android.util.Log.d("CryDetection", "Full 30s audio saved: " + file.getAbsolutePath());
            return file.getAbsolutePath();
        } catch (IOException e) {
            android.util.Log.e("CryDetection", "Failed to save full audio", e);
            return null;
        }
    }

    // ── Ring buffer

    private void writeToRingBuffer(short[] src, int len) {
        int ringSize = CLIP_SAMPLES * 3;
        for (int i = 0; i < len; i++) {
            ringBuffer[ringIndex] = src[i];
            if (++ringIndex >= ringSize) { ringIndex = 0; ringFilled = true; }
        }
    }

    /**
     * Drains the ring buffer, downsamples to 16kHz, then applies:
     *   1. RMS normalization
     *   2. Pre-emphasis filter
     * before returning the clip to the classifier.
     */
    private short[] drainRingBuffer() {
        short[] clip48k = new short[CLIP_SAMPLES * 3];
        if (!ringFilled) {
            System.arraycopy(ringBuffer, 0, clip48k, 0, ringIndex);
        } else {
            int pos = 0;
            for (int i = ringIndex; i < clip48k.length; i++) clip48k[pos++] = ringBuffer[i];
            for (int i = 0; i < ringIndex;              i++) clip48k[pos++] = ringBuffer[i];
        }

        // Step 1 — downsample 48kHz → 16kHz
        short[] clip16k = downsampleTo16k(clip48k);

        // Step 2 — RMS normalization
        clip16k = rmsNormalize(clip16k);

        // Step 3 — pre-emphasis
        clip16k = preEmphasis(clip16k);

        android.util.Log.d("RingBuffer", "clip16k length=" + clip16k.length
                + " clip16k[0]=" + clip16k[0]);
        return clip16k;
    }


//Voting window
//   1. insert() now uses insertForId() so we get the database row id back
//   2. After voting ends, launches FlashActivity (full-screen result)
//      instead of only sending a broadcast — the broadcast now goes out
//      from FlashActivity itself so HomeFragment still updates correctly
//   3. The record id is passed through to FlashActivity → FeedbackActivity
//      so the 5-minute feedback answer can be saved to the right row

    private void startVotingWindow(short[] firstClip, boolean skipFirstVote) {
        updateNotification("Cry detected! Analysing…");
        long windowStart = System.currentTimeMillis();
        long detectedAt  = windowStart;

        Map<String, Integer> votes    = new HashMap<>();
        Map<String, Integer> totalPct = new HashMap<>();

        CryClassifier classifier;
        try {
            classifier = new CryClassifier(this);
        } catch (Exception e) {
            android.util.Log.e("CryDetection", "Failed to load classifier", e);
            isVoting = false;
            isVotingActive = false;
            isAccumulating = false;
            synchronized (fullClipChunks) { fullClipChunks.clear(); }
            // Let HomeFragment know this attempt failed so it can re-enable its UI
            // instead of staying stuck waiting for a result that will never arrive.
            Intent failIntent = new Intent(MainActivity.ACTION_CRY_RESULT);
            failIntent.putExtra(EXTRA_IS_FINAL, true);
            failIntent.putExtra(MainActivity.EXTRA_TOP1_LABEL, "Unknown");
            failIntent.putExtra(MainActivity.EXTRA_TOP1_PERCENT, 0);
            failIntent.putExtra(FlashActivity.EXTRA_RECORD_ID, -1);
            sendBroadcast(failIntent);
            return;
        }

        // For manual triggers, skip classifying the immediate first clip — it's
        // whatever was sitting in the ring buffer the instant the button was
        // pressed, likely silence/ambient noise before the baby is actually
        // crying, which produces an arbitrary low-confidence first vote. Wait
        // for one full interval of real capture before the first classification.
        if (!skipFirstVote) {
            classifyAndVote(firstClip, classifier, votes, totalPct, windowStart);
        }

        // Classify every 5 seconds for the 30-second window
        while (System.currentTimeMillis() - windowStart < VOTING_WINDOW_MS) {
            try { Thread.sleep(VOTING_INTERVAL_MS); } catch (InterruptedException ignored) {}
            if (System.currentTimeMillis() - windowStart >= VOTING_WINDOW_MS) break;
            short[] clip = drainRingBuffer();
            classifyAndVote(clip, classifier, votes, totalPct, windowStart);
        }

        // Stop accumulating and grab the full-window audio (48kHz) for saving
        isAccumulating = false;
        isVotingActive = false; // the actual 30s window is done — cooldown (isVoting) continues separately
        short[] fullClip48k = flattenAccumulatedChunks();

        // Find winner
        String winner     = findWinner(votes);
        int    totalVotes = votes.values().stream().mapToInt(Integer::intValue).sum();
        int    winnerVotes = votes.getOrDefault(winner, 0);
        int    confidence = totalVotes > 0
                ? Math.round((float) winnerVotes / totalVotes * 100) : 0;

        String second    = findSecondPlace(votes, winner);
        int    secondPct = totalVotes > 0
                ? Math.round((float) votes.getOrDefault(second, 0) / totalVotes * 100) : 0;

        android.util.Log.d("CryDetection",
                "Voting done: " + winner + " (" + confidence + "%) from " + totalVotes + " votes");

        // ── Save to database and get the row id back
        int recordId = -1;
        try {
            android.content.SharedPreferences prefs =
                    getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE);
            java.util.concurrent.Future<Long> future =
                    CryRepository.getInstance(getApplicationContext())
                            .insertForId(new CryRecord(detectedAt, winner, confidence, second, secondPct,
                                    prefs.getString(MainActivity.KEY_PARTICIPANT_ID, "unknown"),
                                    prefs.getString(MainActivity.KEY_BABY_ID, "unknown")));
            // Bounded wait — a DB insert should take milliseconds. Without a
            // timeout here, any stall on the executor thread would silently
            // freeze this whole method forever, with no final result ever
            // broadcast and the UI stuck on its last "Xs left" countdown.
            recordId = future.get(10, java.util.concurrent.TimeUnit.SECONDS).intValue();
            // Stamp session-level baby info
            String babyAge  = prefs.getString(MainActivity.KEY_BABY_AGE, null);
            String famLang  = prefs.getString(MainActivity.KEY_FAMILY_LANGUAGE, null);
            if (babyAge != null || famLang != null) {
                CryRepository.getInstance(getApplicationContext())
                        .updateBabyInfo(recordId, babyAge, famLang);
            }
        } catch (Exception e) {
            android.util.Log.e("CryDetection", "DB insert failed or timed out", e);
            // recordId stays -1 — the final broadcast below still fires regardless,
            // so the UI always gets unstuck even if the DB write failed.
        }

        // ── Save the full voting-window audio (downsampled to 16kHz) as a WAV file
        if (recordId != -1 && fullClip48k.length > 0) {
            short[] fullClip16k = downsampleTo16k(fullClip48k);
            String audioPath = saveAudioToFile(fullClip16k, detectedAt);
            if (audioPath != null) {
                CryRepository.getInstance(getApplicationContext())
                        .updateAudioPath(recordId, audioPath);
            }
        }

        // ── Broadcast result to HomeFragment for in-screen overlay
        Intent resultIntent = new Intent(MainActivity.ACTION_CRY_RESULT);
        resultIntent.putExtra(MainActivity.EXTRA_TOP1_LABEL,   winner);
        resultIntent.putExtra(MainActivity.EXTRA_TOP1_PERCENT, confidence);
        resultIntent.putExtra(MainActivity.EXTRA_TOP2_LABEL,   second);
        resultIntent.putExtra(MainActivity.EXTRA_TOP2_PERCENT, secondPct);
        resultIntent.putExtra(FlashActivity.EXTRA_RECORD_ID,   recordId);
        resultIntent.putExtra(EXTRA_IS_FINAL, true);
        sendBroadcast(resultIntent);

        updateNotification("Baby is crying: " + winner + " (" + confidence + "%)");

        // Cooldown — wait 30 seconds before listening for the next cry
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            isVoting = false;
        }, 30_000);
    }


    private void classifyAndVote(short[] clip,
                                 CryClassifier classifier,
                                 Map<String, Integer> votes,
                                 Map<String, Integer> totalPct,
                                 long windowStart) {
        try {
            CryClassifier.PredictionResult result = classifier.predict(clip);
            votes.merge(result.top1Label, 1, Integer::sum);
            totalPct.merge(result.top1Label, result.top1Percent, Integer::sum);

            String currentLeader = findWinner(votes);
            int    totalVotes    = votes.values().stream().mapToInt(Integer::intValue).sum();
            int    leaderVotes   = votes.get(currentLeader);
            int    leaderPct     = Math.round((float) leaderVotes / totalVotes * 100);
            String second        = findSecondPlace(votes, currentLeader);
            int    secondPct     = totalVotes > 0
                    ? Math.round((float) votes.getOrDefault(second, 0) / totalVotes * 100) : 0;

            int elapsedMs    = (int) (System.currentTimeMillis() - windowStart);
            int secondsLeft  = Math.max(0, (VOTING_WINDOW_MS - elapsedMs) / 1000);

            android.util.Log.d("CryDetection",
                    "Vote " + totalVotes + ": " + result.top1Label
                            + " → leader: " + currentLeader + " (" + leaderPct + "%) "
                            + secondsLeft + "s left");

            broadcastInterimResult(currentLeader, leaderPct, second, secondPct, secondsLeft);

        } catch (Exception e) {
            android.util.Log.e("CryDetection", "Classification failed", e);
        }
    }

    private String findWinner(Map<String, Integer> votes) {
        return votes.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("Unknown");
    }

    private String findSecondPlace(Map<String, Integer> votes, String winner) {
        return votes.entrySet().stream()
                .filter(e -> !e.getKey().equals(winner))
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("Unknown");
    }

    private void broadcastInterimResult(String top1, int pct1, String top2, int pct2, int secondsLeft) {
        Intent broadcast = new Intent(MainActivity.ACTION_CRY_RESULT);
        broadcast.putExtra(MainActivity.EXTRA_TOP1_LABEL,   top1);
        broadcast.putExtra(MainActivity.EXTRA_TOP1_PERCENT, pct1);
        broadcast.putExtra(MainActivity.EXTRA_TOP2_LABEL,   top2);
        broadcast.putExtra(MainActivity.EXTRA_TOP2_PERCENT, pct2);
        broadcast.putExtra(EXTRA_IS_FINAL,     false);
        broadcast.putExtra(EXTRA_SECONDS_LEFT, secondsLeft);
        sendBroadcast(broadcast);
    }



    private static double computeRMS(short[] buf, int len) {
        double sum = 0;
        for (int i = 0; i < len; i++) sum += (double) buf[i] * buf[i];
        return Math.sqrt(sum / len);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Cry Detection", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Baby cry detection running in background");
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent openApp = new Intent(this, MainActivity.class);
        openApp.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Baby Cry Classifier")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
    }
}