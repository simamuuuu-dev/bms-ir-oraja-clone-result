package org.oraja.headlessprobe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.text.SimpleDateFormat;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

public final class ReplaySlotRequestExporter {
    private static final ObjectMapper JSON = new ObjectMapper();

    private ReplaySlotRequestExporter() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> options = parseArgs(args);
        Path root = pathOption(options, "root", Paths.get(".")).toAbsolutePath().normalize();
        Path beatorajaHome = pathOption(options, "beatoraja-home", root.getParent()).toAbsolutePath().normalize();
        int slot = (int) Math.max(1L, Math.min(4L, longOption(options, "slot", 4L)));
        String sourcePlayer = options.getOrDefault("source-player", "lr2oraja");
        String sourceJar = options.getOrDefault("source-jar", "lr2oraja.jar");
        String playerName = options.getOrDefault("player-name", "");
        Path playerPath = null;

        JsonNode sys = readJsonIfExists(beatorajaHome.resolve("config_sys.json"));
        if (playerName.isEmpty()) {
            playerName = textOr(sys, "playername", "player1");
        }
        String playerPathText = textOr(sys, "playerpath", "player");
        playerPath = resolvePath(playerPathText, beatorajaHome);

        Path replayFile = pathOption(options, "replay-file", null);
        if (replayFile == null) {
            replayFile = latestReplayFile(playerPath.resolve(playerName).resolve("replay"), slot);
        }
        replayFile = replayFile.toAbsolutePath().normalize();
        if (!Files.exists(replayFile)) {
            throw new IOException("replay file not found: " + replayFile);
        }

        JsonNode brd = readGzipJson(replayFile);
        String sha256 = textOr(brd, "sha256", shaFromReplayFile(replayFile, slot));
        if (sha256.isEmpty()) {
            throw new IOException("replay sha256 is empty: " + replayFile);
        }
        SongRow song = findSong(beatorajaHome, sha256);
        if (!song.found) {
            throw new IOException("songdata.db entry not found for sha256=" + sha256);
        }
        Path bmsPath = resolvePath(song.path, beatorajaHome);
        if (!Files.exists(bmsPath)) {
            throw new IOException("BMS path from songdata.db does not exist: " + bmsPath);
        }

        long nowMs = System.currentTimeMillis();
        String traceId = "public-v1-slot" + slot + "-" + timestampForFile(nowMs) + "-" + safeFile(sha256.substring(0, Math.min(12, sha256.length())));
        Path logsDir = root.resolve("logs");
        Path replaysDir = root.resolve("replays");
        Path requestsDir = root.resolve("requests");
        Path resultsDir = root.resolve("results");
        Path payloadsDir = root.resolve("payloads");
        Path queueDir = root.resolve("queue");
        Path recordsDir = root.resolve("records");
        for (Path dir : new Path[] { logsDir, replaysDir, requestsDir, resultsDir, payloadsDir, queueDir, recordsDir }) {
            Files.createDirectories(dir);
        }

        ObjectNode replay = normalizedReplay(brd);
        Path replayJsonFile = replaysDir.resolve("replay_slot" + slot + "_" + traceId + ".json");
        writeJson(replay, replayJsonFile);

        Path captureFile = logsDir.resolve("replay_slot" + slot + "_chart_meta_" + traceId + ".jsonl");
        ObjectNode meta = JSON.createObjectNode();
        meta.put("schema_version", "post_random_chart_meta.v1");
        meta.put("capture_model", "replay_slot_chart_meta.v1");
        meta.put("created_at_unix_ms", nowMs);
        meta.put("source", "user_reserved_replay_slot");
        meta.put("replay_slot", slot);
        meta.put("source_player_rule", sourcePlayer);
        meta.put("source_player_jar", sourceJar);
        meta.put("sha256", sha256);
        meta.put("title", song.fullTitle());
        meta.put("path", bmsPath.toString());
        meta.put("mode", modeName(song.mode));
        meta.put("songdata_mode", song.mode);
        meta.put("total_notes", song.notes);
        meta.put("lnmode", intValue(brd, "mode", 0));
        meta.put("post_random_chart_available", false);
        meta.put("post_random_chart_reason", "public-v1 uses ReplayData chart options from slot replay; agent chart snapshot is disabled");
        writeJsonLine(captureFile, meta);

        String inputFingerprint = sha256Hex(
                "input|" + sha256 + "|" + intValue(brd, "mode", 0) + "|" + text(brd, "keyinput") + "|"
                        + intValue(brd, "gauge", 0) + "|" + longValue(brd, "randomoptionseed", -1L) + "|"
                        + longValue(brd, "randomoption2seed", -1L) + "|" + intValue(brd, "doubleoption", 0));
        String patternFingerprint = sha256Hex(
                "pattern|" + sha256 + "|" + text(brd, "rand") + "|" + text(brd, "laneShufflePattern") + "|"
                        + text(brd, "pattern"));

        ObjectNode request = JSON.createObjectNode();
        request.put("schema_version", "multi_native_ir.native_recalc_request.v1");
        request.put("created_at", isoNow(nowMs));
        request.put("created_at_unix_ms", nowMs);
        request.put("trace_id", traceId);
        request.put("source_kind", "live_play_replay_slot");
        request.put("source_player_rule", sourcePlayer);
        request.put("source_player_jar", sourceJar);
        request.put("play_mode_mode", "PLAY");
        request.put("validation_source_ok", true);
        request.put("recalc_model", "public_v1_lr2oraja_slot4_beatoraja_clone");
        request.put("clock_model", "virtual_time_fallback_tick");
        request.put("result_authority_policy", "batch_validated_native_beatoraja_engine");
        request.put("actual_play_result_policy", "source_lr2oraja_stock_ir_path");
        request.put("external_tool_outputs_actual_result", false);
        request.put("clone_results_must_set_actual_play_result_false", true);
        request.put("replay_slot", slot);
        request.put("replay_slot_index", slot - 1);
        request.put("replay_file", replayFile.toString());
        request.put("replay_data_file", replayJsonFile.toString());
        request.put("capture_events_file", captureFile.toString());
        request.put("results_dir", resultsDir.toString());
        request.put("ir_payload_dir", payloadsDir.toString());
        request.put("queue_dir", queueDir.toString());
        request.put("records_dir", recordsDir.toString());
        request.put("official_result_file", "");
        request.put("official_gauge_events_file", "");
        request.put("replay_player", text(brd, "player"));
        request.put("replay_chart_sha256", sha256);
        request.put("replay_mode", intValue(brd, "mode", 0));
        request.put("replay_keyinput", text(brd, "keyinput"));
        request.put("replay_keyinput_length", text(brd, "keyinput").length());
        request.put("replay_keylog_count", 0);
        request.put("replay_gauge", intValue(brd, "gauge", 0));
        request.put("replay_date", longValue(brd, "date", 0L));
        request.put("replay_seven_to_nine_pattern", intValue(brd, "sevenToNinePattern", 0));
        request.put("replay_randomoption", intValue(brd, "randomoption", 0));
        request.put("replay_randomoptionseed", longValue(brd, "randomoptionseed", -1L));
        request.put("replay_randomoption2", intValue(brd, "randomoption2", 0));
        request.put("replay_randomoption2seed", longValue(brd, "randomoption2seed", -1L));
        request.put("replay_doubleoption", intValue(brd, "doubleoption", 0));
        request.put("replay_input_fingerprint", inputFingerprint);
        request.put("replay_pattern_fingerprint", patternFingerprint);
        request.put("chart_sha256", sha256);
        request.put("chart_title", song.fullTitle());
        request.put("chart_path", bmsPath.toString());
        request.put("chart_mode", modeName(song.mode));
        request.put("chart_total_notes", song.notes);

        Path requestFile = requestsDir.resolve("native_recalc_request_" + traceId + "_" + nowMs + ".json");
        writeJson(request, requestFile);

        ObjectNode out = JSON.createObjectNode();
        out.put("schema_version", "multi_native_ir.replay_slot_export_result.v1");
        out.put("created_at", isoNow(nowMs));
        out.put("status", "ok");
        out.put("root", root.toString());
        out.put("beatoraja_home", beatorajaHome.toString());
        out.put("source_player_rule", sourcePlayer);
        out.put("source_player_jar", sourceJar);
        out.put("slot", slot);
        out.put("trace_id", traceId);
        out.put("replay_file", replayFile.toString());
        out.put("replay_data_file", replayJsonFile.toString());
        out.put("capture_events_file", captureFile.toString());
        out.put("request_file", requestFile.toString());
        out.put("sha256", sha256);
        out.put("title", song.fullTitle());
        out.put("path", bmsPath.toString());
        System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(out));
    }

    private static ObjectNode normalizedReplay(JsonNode brd) {
        ObjectNode replay = JSON.createObjectNode();
        putText(replay, "player", text(brd, "player"));
        putText(replay, "sha256", text(brd, "sha256"));
        replay.put("mode", intValue(brd, "mode", 0));
        putText(replay, "keyinput", text(brd, "keyinput"));
        replay.put("gauge", intValue(brd, "gauge", 0));
        replay.put("date", longValue(brd, "date", 0L));
        replay.put("seven_to_nine_pattern", intValue(brd, "sevenToNinePattern", 0));
        replay.put("randomoption", intValue(brd, "randomoption", 0));
        replay.put("randomoptionseed", longValue(brd, "randomoptionseed", -1L));
        replay.put("randomoption2", intValue(brd, "randomoption2", 0));
        replay.put("randomoption2seed", longValue(brd, "randomoption2seed", -1L));
        replay.put("doubleoption", intValue(brd, "doubleoption", 0));
        copyIfPresent(replay, brd, "rand", "rand");
        copyIfPresent(replay, brd, "laneShufflePattern", "lane_shuffle_pattern");
        copyIfPresent(replay, brd, "pattern", "pattern");
        copyIfPresent(replay, brd, "config", "config");
        return replay;
    }

    private static Path latestReplayFile(Path replayDir, int slot) throws IOException {
        if (!Files.isDirectory(replayDir)) {
            throw new IOException("replay directory not found: " + replayDir);
        }
        String suffix = slot <= 1 ? ".brd" : "_" + (slot - 1) + ".brd";
        try (Stream<Path> files = Files.list(replayDir)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        if (!name.endsWith(suffix)) return false;
                        if (slot <= 1) {
                            return !(name.endsWith("_1.brd") || name.endsWith("_2.brd") || name.endsWith("_3.brd"));
                        }
                        return true;
                    })
                    .max(Comparator.comparing(path -> {
                        try {
                            return Files.getLastModifiedTime(path).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    }))
                    .orElseThrow(() -> new IOException("slot " + slot + " replay not found in " + replayDir));
        }
    }

    private static JsonNode readGzipJson(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path);
             GZIPInputStream gzip = new GZIPInputStream(input)) {
            return JSON.readTree(gzip);
        }
    }

    private static JsonNode readJsonIfExists(Path path) {
        if (path == null || !Files.exists(path)) {
            return JSON.createObjectNode();
        }
        try {
            return JSON.readTree(path.toFile());
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }

    private static SongRow findSong(Path beatorajaHome, String sha256) throws Exception {
        Path db = beatorajaHome.resolve("songdata.db");
        if (!Files.exists(db)) {
            throw new IOException("songdata.db not found: " + db);
        }
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             PreparedStatement statement = connection.prepareStatement(
                     "select title, subtitle, path, mode, notes from song where sha256 = ? order by adddate desc limit 1")) {
            statement.setString(1, sha256);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return new SongRow();
                }
                SongRow song = new SongRow();
                song.found = true;
                song.title = TextEncodingGuard.sanitize(nullToEmpty(row.getString("title")));
                song.subtitle = TextEncodingGuard.sanitize(nullToEmpty(row.getString("subtitle")));
                song.path = TextEncodingGuard.sanitize(nullToEmpty(row.getString("path")));
                song.mode = row.getInt("mode");
                song.notes = row.getInt("notes");
                return song;
            }
        }
    }

    private static String shaFromReplayFile(Path replayFile, int slot) {
        String name = replayFile.getFileName().toString();
        String suffix = slot <= 1 ? ".brd" : "_" + (slot - 1) + ".brd";
        if (name.endsWith(suffix)) {
            return name.substring(0, name.length() - suffix.length());
        }
        if (name.endsWith(".brd")) {
            return name.substring(0, name.length() - 4);
        }
        return "";
    }

    private static void writeJson(JsonNode node, Path path) throws IOException {
        Files.createDirectories(path.getParent());
        try (OutputStream output = Files.newOutputStream(path)) {
            JSON.writerWithDefaultPrettyPrinter().writeValue(output, node);
        }
    }

    private static void writeJsonLine(Path path, JsonNode node) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, JSON.writeValueAsString(node) + System.lineSeparator(), StandardCharsets.UTF_8);
    }

    private static String modeName(int mode) {
        switch (mode) {
            case 5:
                return "BEAT_5K";
            case 7:
                return "BEAT_7K";
            case 9:
                return "POPN_9K";
            case 10:
                return "BEAT_10K";
            case 14:
                return "BEAT_14K";
            case 24:
                return "KEYBOARD_24K";
            case 48:
                return "KEYBOARD_24K_DOUBLE";
            default:
                return "";
        }
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) {
                continue;
            }
            String key = arg.substring(2);
            String value = "true";
            int equals = key.indexOf('=');
            if (equals >= 0) {
                value = key.substring(equals + 1);
                key = key.substring(0, equals);
            } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                value = args[++i];
            }
            out.put(key, value);
        }
        return out;
    }

    private static Path pathOption(Map<String, String> options, String key, Path fallback) {
        String value = options.get(key);
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        return Paths.get(value);
    }

    private static long longOption(Map<String, String> options, String key, long fallback) {
        String value = options.get(key);
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Path resolvePath(String value, Path base) {
        if (value == null || value.isEmpty()) {
            return base;
        }
        Path path = Paths.get(value);
        if (!path.isAbsolute()) {
            path = base.resolve(path);
        }
        return path.toAbsolutePath().normalize();
    }

    private static void copyIfPresent(ObjectNode target, JsonNode source, String sourceName, String targetName) {
        JsonNode value = source == null ? null : source.get(sourceName);
        if (value != null && !value.isNull()) {
            target.set(targetName, value);
        }
    }

    private static void putText(ObjectNode node, String field, String value) {
        node.put(field, value == null ? "" : value);
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.get(field) == null || node.get(field).isNull()) {
            return "";
        }
        JsonNode value = node.get(field);
        if (value.isTextual()) {
            return value.asText("");
        }
        return value.toString();
    }

    private static String textOr(JsonNode node, String field, String fallback) {
        String value = text(node, field);
        return value.isEmpty() ? fallback : value;
    }

    private static int intValue(JsonNode node, String field, int fallback) {
        if (node == null || node.get(field) == null || node.get(field).isNull()) {
            return fallback;
        }
        return node.get(field).asInt(fallback);
    }

    private static long longValue(JsonNode node, String field, long fallback) {
        if (node == null || node.get(field) == null || node.get(field).isNull()) {
            return fallback;
        }
        return node.get(field).asLong(fallback);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String safeFile(String value) {
        if (value == null || value.isEmpty()) {
            return "unknown";
        }
        return value.replaceAll("[^0-9A-Za-z_.-]", "_");
    }

    private static String timestampForFile(long millis) {
        return new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date(millis));
    }

    private static String isoNow(long millis) {
        return new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT).format(new Date(millis));
    }

    private static String sha256Hex(String text) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return out.toString();
    }

    private static final class SongRow {
        boolean found;
        String title = "";
        String subtitle = "";
        String path = "";
        int mode;
        int notes;

        String fullTitle() {
            if (subtitle == null || subtitle.isEmpty()) {
                return title == null ? "" : title;
            }
            if (title == null || title.isEmpty()) {
                return subtitle;
            }
            return title + " " + subtitle;
        }
    }
}
