package com.bitschool.reading;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

// Listening with Groq's Whisper (whisper-large-v3-turbo, free plan): the reading is cut into pieces at
// his pauses (3.5–12 s), and each piece is sent as soon as it ends, with the story words around his
// place as a hint. Pieces go one at a time, in order; a "too many requests" answer is waited out.
// Events match the on-device listener: each piece comes back as one final utterance.
class CloudListener {

    interface Events {
        void heard(int utterance, String text);
        void warning(String code);
    }

    private static final int RATE = 16000;
    private static final int FRAME = RATE / 50;            // 20 ms
    private static final int MIN_FRAMES = 175;             // 3.5 s: keeps within the free plan's 20 requests a minute
    private static final int MAX_FRAMES = 600;             // 12 s
    private static final int PAUSE_FRAMES = 15;            // 300 ms of quiet ends a piece
    static String URL_ = "https://api.groq.com/openai/v1/audio/transcriptions"; // tests point it elsewhere

    private final String key, model;
    // One spoken answer (not a whole reading): the piece ends at his first pause, and listening stops.
    private final boolean single;
    private volatile boolean answered = false;
    private final String[] story;
    private final Events events;
    private final ExecutorService uploader = Executors.newSingleThreadExecutor();

    private short[] piece = new short[RATE * 14];
    private int pieceLen = 0;
    private final List<Float> frameRms = new ArrayList<>(); // this piece
    private final float[] recent = new float[250];         // the last 5 s, for the noise floor
    private int recentN = 0, quietRun = 0, utterance = 0;
    private volatile int heardWords = 0;
    private short[] partial = new short[FRAME];
    private int partialLen = 0;

    CloudListener(String key, String model, String storyText, boolean single, Events events) {
        this.single = single;
        this.key = key;
        this.model = model == null || model.isEmpty() ? "whisper-large-v3-turbo" : model;
        this.story = storyText == null ? new String[0] : storyText.trim().split("\\s+");
        this.events = events;
    }

    // Microphone audio as it arrives.
    void feed(short[] pcm, int n) {
        for (int i = 0; i < n; i++) {
            partial[partialLen++] = pcm[i];
            if (partialLen == FRAME) { frame(partial); partialLen = 0; }
        }
    }

    private void frame(short[] f) {
        if (pieceLen + FRAME > piece.length) piece = Arrays.copyOf(piece, piece.length * 2);
        System.arraycopy(f, 0, piece, pieceLen, FRAME);
        pieceLen += FRAME;
        double s = 0;
        for (short v : f) s += (double) v * v;
        float rms = (float) Math.sqrt(s / FRAME);
        frameRms.add(rms);
        recent[recentN++ % recent.length] = rms;
        float quiet = quietLevel();
        quietRun = rms < quiet ? quietRun + 1 : 0;
        int frames = frameRms.size();
        if (single) {
            // Short answers: 0.7 s of quiet after some voice ends it (or 8 s in all).
            if (answered) return;
            int voiced = 0;
            for (float r : frameRms) if (r > quiet * 1.5f) voiced++;
            if ((voiced >= 10 && quietRun >= 35) || frames >= 400) {
                answered = true;
                send(Arrays.copyOf(piece, pieceLen), new ArrayList<>(frameRms), quiet);
                pieceLen = 0; frameRms.clear();
            }
            return;
        }
        if ((quietRun >= PAUSE_FRAMES && frames >= MIN_FRAMES) || frames >= MAX_FRAMES) {
            int cut = frames;
            if (frames >= MAX_FRAMES) { // at the quietest moment of the last 2 s
                cut = frames - 100;
                for (int k = frames - 100; k < frames; k++) if (frameRms.get(k) < frameRms.get(cut)) cut = k;
            }
            send(Arrays.copyOf(piece, cut * FRAME), frameRms.subList(0, cut), quiet);
            int rest = pieceLen - cut * FRAME;
            System.arraycopy(piece, cut * FRAME, piece, 0, rest);
            pieceLen = rest;
            List<Float> left = new ArrayList<>(frameRms.subList(cut, frames));
            frameRms.clear();
            frameRms.addAll(left);
            quietRun = 0;
        }
    }

    // Quiet = a bit above the quietest fifth of the last 5 seconds (the room's own noise).
    private float quietLevel() {
        int n = Math.min(recentN, recent.length);
        if (n < 25) return 300f;
        float[] c = Arrays.copyOf(recent, n);
        Arrays.sort(c);
        return Math.max(300f, c[n / 5] * 2.5f);
    }

    // A single answer has been heard and sent: the microphone can close.
    boolean answered() { return answered; }

    // The last words, once he taps I'M DONE.
    void finish() {
        if (answered) return;
        if (frameRms.size() > 25) send(Arrays.copyOf(piece, pieceLen), new ArrayList<>(frameRms), quietLevel());
        pieceLen = 0;
        frameRms.clear();
    }

    // Waits for every piece to come back (at most `seconds`).
    void drain(int seconds) {
        uploader.shutdown();
        try { uploader.awaitTermination(seconds, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
    }

    void cancel() { uploader.shutdownNow(); }

    private void send(short[] pcm, List<Float> rms, float quiet) {
        // A piece with no voice in it isn't sent (saves the free plan's requests).
        int loud = 0;
        for (float r : rms) if (r > quiet * 1.5f) loud++;
        if (loud < 10) return;
        final byte[] wav = wavFile(pcm);
        final int id = utterance++;
        try {
            uploader.execute(() -> {
                String text = upload(wav);
                if (text != null) {
                    heardWords += text.trim().isEmpty() ? 0 : text.trim().split("\\s+").length;
                    events.heard(id, text);
                }
            });
        } catch (Exception ignored) {} // already stopped
    }

    // One piece to Groq, retried while the free plan says "too many requests" (up to about 40 s).
    private String upload(byte[] wav) {
        int at = Math.min(story.length, heardWords);
        StringBuilder prompt = new StringBuilder();
        for (int i = Math.max(0, at - 8); i < Math.min(story.length, at + 60); i++) prompt.append(i > Math.max(0, at - 8) ? " " : "").append(story[i]);
        long waited = 0;
        for (int tries = 0; tries < 6; tries++) {
            HttpURLConnection c = null;
            try {
                String b = "----bitschool" + System.nanoTime();
                c = (HttpURLConnection) new URL(URL_).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setDoOutput(true);
                c.setRequestMethod("POST");
                c.setRequestProperty("Authorization", "Bearer " + key);
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + b);
                try (DataOutputStream out = new DataOutputStream(c.getOutputStream())) {
                    field(out, b, "model", model);
                    field(out, b, "language", "en");
                    field(out, b, "temperature", "0");
                    field(out, b, "response_format", "json");
                    if (prompt.length() > 0) field(out, b, "prompt", prompt.toString());
                    out.writeBytes("--" + b + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"piece.wav\"\r\nContent-Type: audio/wav\r\n\r\n");
                    out.write(wav);
                    out.writeBytes("\r\n--" + b + "--\r\n");
                }
                int code = c.getResponseCode();
                String body = read(code < 400 ? c.getInputStream() : c.getErrorStream());
                if (code == 200) return new JSONObject(body).optString("text", "");
                if (code == 429 && waited < 40000) {
                    long wait = retryAfter(c.getHeaderField("retry-after"), body);
                    if (tries == 0) events.warning("cloud-wait");
                    Thread.sleep(wait);
                    waited += wait;
                    continue;
                }
                events.warning(code == 401 || code == 403 ? "cloud-key" : code == 429 ? "cloud-limit" : "cloud-error");
                return null;
            } catch (InterruptedException e) {
                return null;
            } catch (Exception e) {
                if (tries >= 2) { events.warning("network"); return null; }
                try { Thread.sleep(1500); } catch (InterruptedException ie) { return null; }
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return null;
    }

    private static long retryAfter(String header, String body) {
        try { if (header != null) return (long) (Double.parseDouble(header) * 1000) + 300; } catch (NumberFormatException ignored) {}
        Matcher m = Pattern.compile("try again in ([\\d.]+)\\s*(ms|s)").matcher(body == null ? "" : body);
        if (m.find()) { double v = Double.parseDouble(m.group(1)); return (long) (m.group(2).equals("ms") ? v : v * 1000) + 300; }
        return 5000;
    }

    private static void field(DataOutputStream out, String b, String name, String value) throws java.io.IOException {
        out.writeBytes("--" + b + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n");
        out.write(value.getBytes("UTF-8"));
        out.writeBytes("\r\n");
    }

    private static String read(InputStream in) throws java.io.IOException {
        if (in == null) return "";
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        in.close();
        return o.toString("UTF-8");
    }

    private static byte[] wavFile(short[] pcm) {
        ByteBuffer h = ByteBuffer.allocate(44 + pcm.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes()).putInt(36 + pcm.length * 2).put("WAVE".getBytes()).put("fmt ".getBytes())
            .putInt(16).putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16)
            .put("data".getBytes()).putInt(pcm.length * 2);
        for (short v : pcm) h.putShort(v);
        return h.array();
    }
}
