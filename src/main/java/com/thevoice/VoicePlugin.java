package com.thevoice;

import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

public class VoicePlugin implements VoicechatPlugin {
    private static final String GRAMMAR = "[\"stop\",\"freeze\",\"come\",\"follow\",\"leave\",\"run\","
            + "\"jump\",\"fly\",\"sleep\",\"drop\",\"look\",\"attack\",\"free\","
            + "\"burn\",\"swing\",\"poison\",\"wither\",\"weakness\",\"strength\",\"regeneration\",\"blindness\",\"nausea\",\"darkness\",\"invisibility\",\"glowing\",\"hunger\",\"resistance\",\"absorption\",\"fatigue\",\"damage\",\"faster\",\"slow\",\"slower\",\"[unk]\"]";
    private static final Pattern TEXT = Pattern.compile("\"text\"\\s*:\\s*\"([^\"]*)\"");

    private static class Speech {
        OpusDecoder decoder;
        Recognizer recognizer;
        long lastPacket;
        boolean talking;
    }

    // All speech work happens on this one thread.
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "thevoice-speech");
        t.setDaemon(true);
        return t;
    });
    private final Map<UUID, Speech> speakers = new HashMap<>();
    private VoicechatApi api;
    private Model model;

    @Override
    public String getPluginId() {
        return "thevoice";
    }

    @Override
    public void initialize(VoicechatApi api) {
        this.api = api;
        Path path = FabricLoader.getInstance().getConfigDir().resolve("thevoice/model");
        if (!Files.isDirectory(path.resolve("am"))) {
            System.err.println("[The Voice] No speech model found. Put the Vosk model in " + path);
            return;
        }
        try {
            model = new Model(path.toString());
        } catch (Exception e) {
            e.printStackTrace();
            return;
        }
        worker.scheduleAtFixedRate(this::finishQuietSpeakers, 200, 200, TimeUnit.MILLISECONDS);
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(MicrophonePacketEvent.class, this::onMic);
    }

    private void onMic(MicrophonePacketEvent event) {
        VoicechatConnection connection = event.getSenderConnection();
        if (model == null || connection == null) return;
        if (!(connection.getPlayer().getPlayer() instanceof ServerPlayer player)) return;
        UUID id = player.getUUID();
        if (!TheVoice.HOLDERS.contains(id)) return; // only listens to whoever holds the flower
        byte[] opus = event.getPacket().getOpusEncodedData().clone();
        worker.execute(() -> hear(id, opus));
    }

    private void hear(UUID id, byte[] opus) {
        try {
            Speech s = speakers.get(id);
            if (s == null) {
                s = new Speech();
                s.decoder = api.createDecoder();
                s.recognizer = new Recognizer(model, 48000f, GRAMMAR);
                speakers.put(id, s);
            }
            if (opus.length == 0) { // player stopped talking
                finish(id, s);
                return;
            }
            short[] pcm = s.decoder.decode(opus);
            s.talking = true;
            s.lastPacket = System.currentTimeMillis();
            if (s.recognizer.acceptWaveForm(pcm, pcm.length)) send(id, s.recognizer.getResult());
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void finishQuietSpeakers() {
        long now = System.currentTimeMillis();
        speakers.forEach((id, s) -> {
            if (s.talking && now - s.lastPacket > 500) finish(id, s);
        });
    }

    private void finish(UUID id, Speech s) {
        if (!s.talking) return;
        s.talking = false;
        send(id, s.recognizer.getFinalResult());
        s.decoder.resetState();
    }

    private void send(UUID id, String json) {
        Matcher m = TEXT.matcher(json);
        MinecraftServer server = TheVoice.server;
        if (server == null || !m.find() || m.group(1).isBlank()) return;
        String text = m.group(1);
        server.execute(() -> TheVoice.command(id, text));
    }
}
