package org.oraja.headlessprobe;

import bms.model.BMSModel;
import bms.model.Mode;
import bms.model.Note;
import bms.player.beatoraja.BMSPlayerMode;
import bms.player.beatoraja.ClearType;
import bms.player.beatoraja.Config;
import bms.player.beatoraja.PlayConfig;
import bms.player.beatoraja.PlayModeConfig;
import bms.player.beatoraja.PlayerConfig;
import bms.player.beatoraja.PlayerData;
import bms.player.beatoraja.PlayerResource;
import bms.player.beatoraja.ReplayData;
import bms.player.beatoraja.ScoreData;
import bms.player.beatoraja.TimerManager;
import bms.player.beatoraja.audio.AudioDriver;
import bms.player.beatoraja.input.BMSPlayerInputDevice;
import bms.player.beatoraja.input.BMSPlayerInputProcessor;
import bms.player.beatoraja.input.KeyInputLog;
import bms.player.beatoraja.pattern.PatternModifyLog;
import bms.player.beatoraja.play.BMSPlayer;
import bms.player.beatoraja.play.GrooveGauge;
import bms.player.beatoraja.play.JudgeManager;
import bms.player.beatoraja.play.LaneProperty;
import bms.player.beatoraja.play.PlaySkin;
import bms.player.beatoraja.play.PomyuCharaProcessor;
import bms.player.beatoraja.play.bga.BGAProcessor;
import bms.player.beatoraja.song.SongData;
import bms.player.beatoraja.MainController;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntMap;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import sun.misc.Unsafe;

import java.io.BufferedReader;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

public final class OrajaNativeShellProbe {
    private static final ObjectMapper JSON = new ObjectMapper();

    private OrajaNativeShellProbe() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> options = parseArgs(args);
        Path root = pathOption(options, "root", Paths.get(".")).toAbsolutePath().normalize();
        Path request = pathOption(options, "request", latestRequest(root.resolve("requests"))).toAbsolutePath().normalize();
        Path beatorajaHome = pathOption(options, "beatoraja-home", root.getParent()).toAbsolutePath().normalize();
        Path targetJar = pathOption(options, "target-jar", beatorajaHome.resolve("beatoraja.jar")).toAbsolutePath().normalize();
        String targetJarRole = options.getOrDefault("target-jar-role", "beatoraja");
        String forceRuleSet = options.getOrDefault("force-rule-set", "");
        Path cloneProfileFile = pathOption(options, "clone-profile-file",
                root.resolve("config").resolve("clone-rule-profiles.json")).toAbsolutePath().normalize();
        String cloneProfileId = options.getOrDefault("clone-profile-id", "");
        boolean driveReplay = boolOption(options, "drive", false);
        long driverTickUs = longOption(options, "driver-tick-us", 1000L);
        boolean driverEventUpdates = boolOption(options, "driver-event-updates", false);
        boolean driverUseCapturedTicks = boolOption(options, "driver-use-captured-ticks", true);
        boolean driverTraceDeltas = boolOption(options, "driver-trace-deltas", false);
        int driverTraceDeltaLimit = (int) Math.max(0L, longOption(options, "driver-trace-delta-limit", 5000L));
        if (driverTickUs <= 0) {
            driverTickUs = 1000L;
        }

        long started = System.nanoTime();
        long readStarted = System.nanoTime();
        JsonNode requestJson = JSON.readTree(request.toFile());
        String replayPathText = text(requestJson, "replay_data_file");
        CloneRuleProfile cloneProfile = CloneRuleProfile.load(cloneProfileFile, cloneProfileId, forceRuleSet, targetJar);
        Path replayPath = replayPathText.isEmpty() ? null : resolvePath(replayPathText, request.getParent());
        boolean replayInputFromRequest = replayPath == null || !Files.exists(replayPath);
        JsonNode replayJson = replayInputFromRequest
                ? replayJsonFromRequest(requestJson)
                : JSON.readTree(replayPath.toFile());
        String replayInputSource = replayInputFromRequest ? "request_replay_keyinput" : "replay_data_file";
        long readElapsedMs = elapsedMs(readStarted);

        Path captureEventsPath = resolvePath(text(requestJson, "capture_events_file"), request.getParent());
        long captureStarted = System.nanoTime();
        CaptureSummary capture = readCaptureSummary(captureEventsPath);
        long captureElapsedMs = elapsedMs(captureStarted);

        String traceId = text(requestJson, "trace_id");
        Path resultsDir = resolvePath(textOr(requestJson, "results_dir", root.resolve("results").toString()), root);
        Files.createDirectories(resultsDir);
        String outputPrefix = driveReplay
                ? "worker_result_oraja_native_replay_driver_probe_"
                : "worker_result_oraja_native_shell_probe_";
        Path output = resultsDir.resolve(outputPrefix
                + safeFile(traceId) + "_" + timestamp() + ".json");

        ArrayNode failures = JSON.createArrayNode();
        ObjectNode ruleSetOverride = applyRuleSetOverride(forceRuleSet, failures);
        if (!Files.exists(targetJar)) {
            failures.add("target jar not found: " + targetJar);
        }
        if (replayPathText.isEmpty() && text(requestJson, "replay_keyinput").isEmpty()) {
            failures.add("replay_data_file is missing and replay_keyinput is empty");
        } else if (replayPath != null && !Files.exists(replayPath)
                && text(requestJson, "replay_keyinput").isEmpty()) {
            failures.add("replay_data_file not found: " + replayPath);
        }
        if (!Files.exists(captureEventsPath)) {
            failures.add("capture_events_file not found: " + captureEventsPath);
        }
        if (capture.meta == null) {
            failures.add("post_random_chart_meta.v1 not found in capture_events_file");
        }

        Path bmsPath = null;
        if (capture.meta != null) {
            bmsPath = resolvePath(text(capture.meta, "path"), captureEventsPath.getParent());
            if (!Files.exists(bmsPath)) {
                failures.add("BMS path from post_random_chart_meta does not exist: " + bmsPath);
            }
        }

        ReplayData replayData = reconstructReplayData(replayJson, failures);
        KeylogSummary keylog = summarizeKeylog(replayData.keylog);

        ShellSummary shell = new ShellSummary();
        BmsSummary bms = new BmsSummary();
        DriveSummary drive = new DriveSummary();
        ObjectNode officialComparison = JSON.createObjectNode();
        ObjectNode nativeRuntimeOverrides = JSON.createObjectNode();
        ObjectNode customRuleApplication = JSON.createObjectNode();
        long decodeElapsedMs = 0L;
        long constructElapsedMs = 0L;
        long judgeInitElapsedMs = 0L;
        long driveElapsedMs = 0L;

        if (bmsPath != null && Files.exists(bmsPath)) {
            long decodeStarted = System.nanoTime();
            Config config = new Config();
            config.validate();
            config.setBga(Config.BGA_OFF);
            config.setUpdatesong(false);

            PlayerRuntimeConfig runtimePlayerConfig = readRuntimePlayerConfig(beatorajaHome, requestJson, failures);
            PlayerConfig playerConfig = minimalPlayerConfig(replayData, runtimePlayerConfig, requestJson, failures);

            PlayerResource resource = UnsafeAccess.allocate(PlayerResource.class);
            setResourceBase(resource, config, playerConfig, BMSPlayerMode.PLAY, replayData);

            try {
                BMSModel model = resource.loadBMSModel(bmsPath, playerConfig.getLnmode());
                decodeElapsedMs = elapsedMs(decodeStarted);
                if (model == null) {
                    failures.add("PlayerResource.loadBMSModel returned null: " + bmsPath);
                } else {
                    populateBmsSummary(bms, model, resource, true);
                    setResourceModel(resource, model);

                    long constructStarted = System.nanoTime();
                    TimerManager timer = new TimerManager();
                    BMSPlayerInputProcessor input = minimalInputProcessor();
                    MainController main = minimalMainController(timer, resource, config, playerConfig, input);
                    BMSPlayer player = new BMSPlayer(main, resource);
                    timer.setMainState(player);
                    constructElapsedMs = elapsedMs(constructStarted);
                    shell.playerConstructed = true;

                    BMSModel effectiveModel = (BMSModel) UnsafeAccess.getField(player, "model");
                    if (effectiveModel == null) {
                        effectiveModel = model;
                    }
                    setResourceModel(resource, effectiveModel);
                    populateBmsSummary(bms, effectiveModel, resource, true);

                    long judgeStarted = System.nanoTime();
                    LaneProperty laneProperty = new LaneProperty(effectiveModel.getMode());
                    UnsafeAccess.setField(player, "laneProperty", laneProperty);
                    shell.lanePropertyInitialized = true;

                    BGAProcessor fakeBga = UnsafeAccess.allocate(BGAProcessor.class);
                    UnsafeAccess.setField(fakeBga, "player", playerConfig);
                    UnsafeAccess.setField(player, "bga", fakeBga);
                    shell.fakeBgaInstalled = true;

                    UnsafeAccess.setField(player, "skin", minimalPlaySkin());
                    shell.fakePlaySkinInstalled = true;

                    Object keyInput = minimalKeyInputProcessor(player, laneProperty);
                    UnsafeAccess.setField(player, "keyinput", keyInput);
                    shell.keyinputInitialized = true;

                    JudgeManager judge = new JudgeManager(player);
                    UnsafeAccess.setField(player, "judge", judge);
                    judge.init(effectiveModel, resource);
                    nativeRuntimeOverrides = applyNativeRuntimeOverrides(judge, forceRuleSet, failures);
                    customRuleApplication = applyCloneRuleProfile(judge, player, effectiveModel, cloneProfile, failures);
                    judgeInitElapsedMs = elapsedMs(judgeStarted);
                    shell.judgeInitialized = true;

                    ScoreData score = judge.getScoreData();
                    shell.scoreNotes = score == null ? 0 : score.getNotes();
                    shell.scoreSha256 = score == null ? "" : nullToEmpty(score.getSha256());
                    shell.scorePlaymode = score == null || score.getPlaymode() == null ? "" : score.getPlaymode().name();
                    shell.judgeCountPg = judge.getJudgeCount(0);
                    shell.judgeCountGr = judge.getJudgeCount(1);
                    shell.judgeCountGd = judge.getJudgeCount(2);
                    shell.judgeCountBd = judge.getJudgeCount(3);
                    shell.judgeCountPr = judge.getJudgeCount(4);
                    shell.judgeCountMs = judge.getJudgeCount(5);

                    if (player.getGauge() != null) {
                        shell.gaugePresent = true;
                        shell.gaugeType = player.getGauge().getType();
                        shell.gaugeTypeLength = player.getGauge().getGaugeTypeLength();
                        shell.gaugeValue = player.getGauge().getValue();
                    }

                    shell.replayMode = "PLAY_WITH_REPLAYDATA_CHART_OPTIONS";
                    shell.originalMode = resource.getOriginalMode() == null ? "" : resource.getOriginalMode().name();
                    shell.effectiveMode = effectiveModel.getMode() == null ? "" : effectiveModel.getMode().name();
                    shell.effectiveTotalNotes = effectiveModel.getTotalNotes();
                    shell.effectiveSha256 = nullToEmpty(effectiveModel.getSHA256());

                    if (driveReplay) {
                        long driveStarted = System.nanoTime();
                        long[] driverTickSource = driverUseCapturedTicks ? capture.judgeTickArray() : new long[0];
                        drive = driveNativeReplay(replayData, timer, input, judge, player, effectiveModel,
                                playerConfig, runtimePlayerConfig, driverTickUs, driverTickSource,
                                driverEventUpdates, driverTraceDeltas, driverTraceDeltaLimit);
                        drive.useCapturedTicks = driverUseCapturedTicks;
                        driveElapsedMs = elapsedMs(driveStarted);
                        drive.elapsedMs = driveElapsedMs;
                        officialComparison = compareOfficialResult(requestJson, request.getParent(), drive);
                    }
                }
            } catch (Throwable t) {
                failures.add("native shell probe failed: " + t.getClass().getName() + ": " + nullToEmpty(t.getMessage()));
                shell.failureClass = t.getClass().getName();
                shell.failureMessage = nullToEmpty(t.getMessage());
            }
        }
        applySongDataMetadata(beatorajaHome, bms);

        compareText(failures, "replay sha256 vs request replay_chart_sha256",
                text(replayJson, "sha256"), text(requestJson, "replay_chart_sha256"));
        if (capture.meta != null) {
            compareText(failures, "capture meta sha256 vs replay sha256",
                    text(capture.meta, "sha256"), text(replayJson, "sha256"));
            compareText(failures, "capture meta mode vs native shell model mode",
                    text(capture.meta, "mode"), bms.mode);
        }
        int requestKeylogCount = intValue(requestJson, "replay_keylog_count", -1);
        if (requestKeylogCount > 0) {
            compareInt(failures, "request replay_keylog_count vs replay keylog length",
                    requestKeylogCount, keylog.count);
        } else if (keylog.count <= 0) {
            failures.add("decoded replay keylog is empty");
        }
        if (!keylog.ordered) {
            failures.add("replay keylog time is not nondecreasing");
        }
        boolean replaySlotManifestCapture = capture.meta != null
                && ("replay_slot_chart_meta.v1".equals(text(capture.meta, "schema_version"))
                || "replay_slot_chart_meta.v1".equals(text(capture.meta, "capture_model"))
                || "user_reserved_replay_slot".equals(text(capture.meta, "source")));
        if (capture.postRandomNoteCount <= 0 && !replaySlotManifestCapture) {
            failures.add("post_random_chart.v1 note snapshot is empty");
        }
        if (!shell.playerConstructed) {
            failures.add("BMSPlayer constructor was not completed");
        }
        if (!shell.judgeInitialized) {
            failures.add("JudgeManager was not initialized");
        }
        if (!shell.gaugePresent) {
            failures.add("GrooveGauge was not created");
        }
        if (shell.scoreNotes <= 0) {
            failures.add("JudgeManager ScoreData notes is empty");
        }

        long totalElapsedMs = elapsedMs(started);
        boolean ready = failures.size() == 0;

        ObjectNode result = JSON.createObjectNode();
        result.put("schema_version", "multi_native_ir.worker_result.v1");
        result.put("created_at", isoNow());
        result.put("rule", "oraja");
        result.put("runner_status", ready
                ? (driveReplay ? "native_replay_driver_ready" : "native_shell_ready")
                : (driveReplay ? "native_replay_driver_failed" : "native_shell_failed"));
        result.put("runner_model", driveReplay
                ? "post_play_headless_fast_replay_native_driver_probe"
                : "post_play_headless_fast_replay_native_shell_probe");
        result.put("requested_runner_model", text(requestJson, "recalc_model"));
        result.put("clock_model", "virtual_time");
        result.put("result_authority", driveReplay
                ? "native_judgemanager_replay_driver_probe_not_publication_ready"
                : "no_result_native_shell_probe_only");
        result.put("publication_eligible", false);
        result.put("source_request", request.toString());
        result.put("trace_id", traceId);
        result.put("beatoraja_home", beatorajaHome.toString());
        result.put("beatoraja_jar", targetJar.toString());
        result.put("target_jar", targetJar.toString());
        result.put("target_jar_name", targetJar.getFileName() == null ? "" : targetJar.getFileName().toString());
        result.put("target_jar_role", targetJarRole);
        result.set("rule_set_override", ruleSetOverride);
        result.set("native_runtime_overrides", nativeRuntimeOverrides);
        result.set("clone_rule_profile", cloneProfile.toJson());
        result.set("custom_rule_application", customRuleApplication);
        result.put("replay_data_file", replayPath == null ? "" : replayPath.toString());
        result.put("replay_input_source", replayInputSource);
        result.put("capture_events_file", captureEventsPath.toString());
        result.put("elapsed_ms", totalElapsedMs);
        result.set("phase_elapsed_ms", phaseElapsed(readElapsedMs, captureElapsedMs, decodeElapsedMs,
                constructElapsedMs, judgeInitElapsedMs, driveElapsedMs));
        result.set("bms_model", bms.toJson());
        result.set("replay_keylog", keylog.toJson());
        result.set("capture_snapshot", capture.toJson());
        result.set("native_shell", shell.toJson());
        if (driveReplay) {
            result.set("native_replay_driver", drive.toJson());
            result.set("official_comparison", officialComparison);
        }
        ObjectNode slo = result.putObject("headless_slo_probe");
        slo.put("max_elapsed_ms", 10000);
        slo.put("native_shell_elapsed_ms", totalElapsedMs);
        slo.put("native_shell_under_10s", totalElapsedMs <= 10000);
        if (driveReplay) {
            slo.put("native_replay_driver_elapsed_ms", totalElapsedMs);
            slo.put("native_replay_driver_under_10s", totalElapsedMs <= 10000);
        }
        slo.put("media_loaded", false);
        slo.put("gui_created", false);
        slo.put("native_bms_player_constructed", shell.playerConstructed);
        slo.put("native_judge_manager_initialized", shell.judgeInitialized);
        result.set("failures", failures);
        result.put("next_required_step", driveReplay
                ? "compare native replay driver output across several real replay captures, then promote to guarded worker"
                : "drive native JudgeManager with ReplayData KeyInputLog and virtual time, then compare ScoreData to official_result");

        JSON.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), result);
        System.out.println(output);
        if (!ready) {
            System.exit(2);
        }
    }

    private static ObjectNode phaseElapsed(long readMs, long captureMs, long decodeMs, long constructMs,
                                           long judgeInitMs, long driveMs) {
        ObjectNode node = JSON.createObjectNode();
        node.put("read_request_and_replay_ms", readMs);
        node.put("read_capture_events_ms", captureMs);
        node.put("decode_bms_model_ms", decodeMs);
        node.put("construct_native_bmsplayer_ms", constructMs);
        node.put("initialize_native_judgemanager_ms", judgeInitMs);
        node.put("drive_native_replay_ms", driveMs);
        return node;
    }

    private static void setResourceBase(PlayerResource resource, Config config, PlayerConfig playerConfig,
                                        BMSPlayerMode mode, ReplayData replayData) throws Exception {
        UnsafeAccess.setField(resource, "config", config);
        UnsafeAccess.setField(resource, "pconfig", playerConfig);
        UnsafeAccess.setField(resource, "mode", mode);
        UnsafeAccess.setField(resource, "playerdata", new PlayerData());
        UnsafeAccess.setField(resource, "updateScore", true);
        UnsafeAccess.setField(resource, "updateCourseScore", true);
        UnsafeAccess.setField(resource, "coursegauge", new Array<>());
        UnsafeAccess.setField(resource, "courseReplay", new Array<>());
        UnsafeAccess.setField(resource, "replay", replayData);
        UnsafeAccess.setField(resource, "chartOption", replayData);
        UnsafeAccess.setField(resource, "orgGaugeOption", replayData.gauge);
        UnsafeAccess.setField(resource, "assist", 0);
        UnsafeAccess.setField(resource, "tablename", "");
        UnsafeAccess.setField(resource, "tablelevel", "");
    }

    private static void setResourceModel(PlayerResource resource, BMSModel model) throws Exception {
        UnsafeAccess.setField(resource, "model", model);
        UnsafeAccess.setField(resource, "orgmode", model.getMode());
        UnsafeAccess.setField(resource, "songdata", new SongData(model, false));
    }

    private static MainController minimalMainController(TimerManager timer, PlayerResource resource, Config config,
                                                        PlayerConfig playerConfig, BMSPlayerInputProcessor input)
            throws Exception {
        MainController main = UnsafeAccess.allocate(MainController.class);
        UnsafeAccess.setField(main, "timer", timer);
        UnsafeAccess.setField(main, "resource", resource);
        UnsafeAccess.setField(main, "config", config);
        UnsafeAccess.setField(main, "player", playerConfig);
        UnsafeAccess.setField(main, "audio", new NoOpAudioDriver());
        UnsafeAccess.setField(main, "input", input);
        return main;
    }

    private static BMSPlayerInputProcessor minimalInputProcessor() throws Exception {
        BMSPlayerInputProcessor input = UnsafeAccess.allocate(BMSPlayerInputProcessor.class);
        boolean[] keystate = new boolean[BMSPlayerInputProcessor.KEYSTATE_SIZE];
        long[] time = new long[BMSPlayerInputProcessor.KEYSTATE_SIZE];
        Arrays.fill(time, Long.MIN_VALUE);
        UnsafeAccess.setField(input, "enable", true);
        UnsafeAccess.setField(input, "keystate", keystate);
        UnsafeAccess.setField(input, "time", time);
        UnsafeAccess.setField(input, "type", BMSPlayerInputDevice.Type.KEYBOARD);
        return input;
    }

    private static Object minimalKeyInputProcessor(BMSPlayer player, LaneProperty laneProperty) throws Exception {
        Class<?> type = Class.forName("bms.player.beatoraja.play.KeyInputProccessor");
        Constructor<?> constructor = type.getDeclaredConstructor(BMSPlayer.class, LaneProperty.class);
        constructor.setAccessible(true);
        return constructor.newInstance(player, laneProperty);
    }

    private static ObjectNode applyRuleSetOverride(String requested, ArrayNode failures) {
        ObjectNode node = JSON.createObjectNode();
        node.put("requested", nullToEmpty(requested));
        node.put("applied", false);
        node.put("source", "");
        node.put("target", "");
        node.put("source_rule_count", 0);
        node.put("target_rule_count_before", 0);
        node.put("target_rule_count_after", 0);
        node.put("error", "");
        if (requested == null || requested.isEmpty() || "none".equalsIgnoreCase(requested)) {
            return node;
        }
        if (!"beatoraja".equalsIgnoreCase(requested)) {
            String error = "unsupported force-rule-set: " + requested;
            node.put("error", error);
            failures.add(error);
            return node;
        }
        try {
            Class<?> ruleSetClass = Class.forName("bms.player.beatoraja.play.BMSPlayerRuleSet");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object source = Enum.valueOf((Class<? extends Enum>) ruleSetClass.asSubclass(Enum.class), "Beatoraja");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object target = Enum.valueOf((Class<? extends Enum>) ruleSetClass.asSubclass(Enum.class), "LR2");
            Field ruleset = ruleSetClass.getDeclaredField("ruleset");
            ruleset.setAccessible(true);
            Object sourceRules = ruleset.get(source);
            Object targetRulesBefore = ruleset.get(target);
            UnsafeAccess.setObjectFieldRaw(target, "ruleset", sourceRules);
            Object targetRulesAfter = ruleset.get(target);
            node.put("applied", targetRulesAfter == sourceRules);
            node.put("source", "Beatoraja");
            node.put("target", "LR2");
            node.put("source_rule_count", sourceRules == null ? 0 : java.lang.reflect.Array.getLength(sourceRules));
            node.put("target_rule_count_before", targetRulesBefore == null ? 0 : java.lang.reflect.Array.getLength(targetRulesBefore));
            node.put("target_rule_count_after", targetRulesAfter == null ? 0 : java.lang.reflect.Array.getLength(targetRulesAfter));
            if (targetRulesAfter != sourceRules) {
                String error = "force-rule-set beatoraja did not replace LR2 ruleset";
                node.put("error", error);
                failures.add(error);
            }
        } catch (Throwable t) {
            String error = "force-rule-set beatoraja failed: " + t.getClass().getName() + ": " + nullToEmpty(t.getMessage());
            node.put("error", error);
            failures.add(error);
        }
        return node;
    }

    private static ObjectNode applyNativeRuntimeOverrides(JudgeManager judge, String requestedRuleSet, ArrayNode failures) {
        ObjectNode node = JSON.createObjectNode();
        node.put("requested_rule_set", nullToEmpty(requestedRuleSet));
        node.put("lr2_multi_bad_requested", false);
        node.put("lr2_multi_bad_field_present", false);
        node.put("lr2_multi_bad_disabled", false);
        node.put("lr2_multi_bad_enabled_after", false);
        node.put("error", "");
        if (requestedRuleSet == null || !"beatoraja".equalsIgnoreCase(requestedRuleSet)) {
            return node;
        }
        node.put("lr2_multi_bad_requested", true);
        try {
            Object collector = UnsafeAccess.getField(judge, "multiBadCollector");
            node.put("lr2_multi_bad_field_present", true);
            if (collector == null) {
                node.put("lr2_multi_bad_disabled", true);
                return node;
            }
            java.lang.reflect.Method setEnabled = collector.getClass().getDeclaredMethod("setEnabled", boolean.class);
            setEnabled.setAccessible(true);
            setEnabled.invoke(collector, false);
            Object enabled = UnsafeAccess.getField(collector, "enabled");
            boolean enabledAfter = enabled instanceof Boolean && (Boolean) enabled;
            node.put("lr2_multi_bad_enabled_after", enabledAfter);
            node.put("lr2_multi_bad_disabled", !enabledAfter);
            if (enabledAfter) {
                String error = "LR2 MultiBadCollector remained enabled after beatoraja runtime override";
                node.put("error", error);
                failures.add(error);
            }
        } catch (NoSuchFieldException noField) {
            node.put("lr2_multi_bad_field_present", false);
            node.put("lr2_multi_bad_disabled", true);
        } catch (Throwable t) {
            String error = "LR2 MultiBadCollector override failed: "
                    + t.getClass().getName() + ": " + nullToEmpty(t.getMessage());
            node.put("error", error);
            failures.add(error);
        }
        return node;
    }

    private static ObjectNode applyCloneRuleProfile(JudgeManager judge, BMSPlayer player, BMSModel model,
                                                    CloneRuleProfile profile, ArrayNode failures) {
        ObjectNode node = JSON.createObjectNode();
        node.put("profile_id", profile.id);
        node.put("profile_kind", profile.profileKind);
        node.put("base_clone", profile.baseClone);
        node.put("custom_judge_requested", profile.customJudgeEnabled);
        node.put("custom_judge_applied", false);
        node.put("custom_judge_ms_window_applied", false);
        node.put("custom_judge_pr_window_applied", false);
        node.put("custom_judge_pr_window_reason", "");
        node.put("custom_gauge_requested", profile.customGaugeEnabled);
        node.put("custom_gauge_applied", false);
        node.put("custom_gauge_preset", profile.gaugePreset);
        node.put("error", "");
        if (!profile.customJudgeEnabled && !profile.customGaugeEnabled) {
            node.put("mode", "native_official_preset");
            return node;
        }
        ArrayNode warnings = node.putArray("warnings");
        try {
            if (profile.customJudgeEnabled) {
                String validation = profile.validateJudgeWindows();
                if (!validation.isEmpty()) {
                    node.put("error", validation);
                    failures.add(validation);
                    return node;
                }
                long[][] noteWindow = profile.noteJudgeTableUs();
                String tableShape = setJudgeTableField(judge, "nmjudge", noteWindow);
                setJudgeTableField(judge, "smjudge", noteWindow);
                setJudgeTableField(judge, "cnendmjudge", noteWindow);
                setJudgeTableField(judge, "scnendmjudge", noteWindow);
                UnsafeAccess.setField(judge, "mjudgestart", minJudgeStart(noteWindow));
                UnsafeAccess.setField(judge, "mjudgeend", maxJudgeEnd(noteWindow));
                node.put("custom_judge_applied", true);
                node.put("custom_judge_table_shape", tableShape);
                node.put("custom_judge_ms_window_applied", true);
                node.set("custom_judge_windows_ms", profile.judgeWindowsToJson());
                if (Math.abs(profile.prFastWindowMs - profile.bdFastWindowMs) > 0.0001d
                        || Math.abs(profile.prSlowWindowMs - profile.bdSlowWindowMs) > 0.0001d) {
                    String reason = "PR is stored in the profile, but the native missed-POOR timeout is tied to the base clone's BD slow boundary inside JudgeManager.update(). PG/GR/GD/BD/MS timing tables were applied.";
                    node.put("custom_judge_pr_window_reason", reason);
                    warnings.add(reason);
                } else {
                    node.put("custom_judge_pr_window_reason",
                            "PR matches the BD boundary, so native missed-POOR behavior is unchanged.");
                }
            }
            if (profile.customGaugeEnabled) {
                GrooveGauge grooveGauge = player.getGauge();
                if (grooveGauge == null) {
                    warnings.add("GrooveGauge is not present; custom gauge values were not applied.");
                } else {
                    int applied = 0;
                    GaugeOverride hardBase = profile.gaugeOverrideByType(3);
                    ArrayNode effectiveGauges = JSON.createArrayNode();
                    for (GaugeOverride gaugeOverride : profile.gaugeOverrides) {
                        if (gaugeOverride == null) continue;
                        if (gaugeOverride.type < 0 || gaugeOverride.type >= grooveGauge.getGaugeTypeLength()) {
                            warnings.add("Gauge type out of range: " + gaugeOverride.name + "=" + gaugeOverride.type);
                            continue;
                        }
                        GrooveGauge.Gauge gauge = grooveGauge.getGauge(gaugeOverride.type);
                        if (gauge == null) {
                            warnings.add("Gauge not found: " + gaugeOverride.name + "=" + gaugeOverride.type);
                            continue;
                        }
                        GaugeOverride effective = profile.effectiveGaugeOverride(gaugeOverride, model, hardBase);
                        UnsafeAccess.setObjectFieldRaw(gauge, "gauge", effective.delta.clone());
                        UnsafeAccess.setFloatFieldRaw(gauge, "value", effective.initial);
                        Object element = UnsafeAccess.getField(gauge, "element");
                        if (element != null) {
                            UnsafeAccess.setFloatFieldRaw(element, "init", effective.initial);
                            UnsafeAccess.setFloatFieldRaw(element, "border", effective.clearThreshold);
                            if (effective.setMinMax) {
                                UnsafeAccess.trySetFloatFieldRaw(element, "min", effective.min);
                                UnsafeAccess.trySetFloatFieldRaw(element, "max", effective.max);
                            }
                            if (effective.setDeath) {
                                if (!UnsafeAccess.trySetFloatFieldRaw(element, "death", effective.death)) {
                                    warnings.add("Gauge death threshold is not available in this jar: " + effective.name);
                                }
                            }
                            if (effective.setGuts) {
                                UnsafeAccess.trySetObjectFieldRaw(element, "guts", effective.guts);
                            }
                        }
                        effectiveGauges.add(effective.toJson());
                        applied++;
                    }
                    node.put("custom_gauge_applied", applied > 0);
                    node.put("custom_gauge_applied_count", applied);
                    node.set("custom_gauges", profile.gaugeOverridesToJson());
                    node.set("custom_gauges_effective", effectiveGauges);
                }
            }
        } catch (Throwable t) {
            String error = "clone rule profile application failed: "
                    + t.getClass().getName() + ": " + nullToEmpty(t.getMessage());
            node.put("error", error);
            failures.add(error);
        }
        return node;
    }

    private static String setJudgeTableField(Object target, String fieldName, long[][] table) throws Exception {
        Field field = UnsafeAccess.findField(target.getClass(), fieldName);
        field.setAccessible(true);
        Class<?> type = field.getType();
        if (type == long[][].class) {
            field.set(target, copyJudgeTable(table));
            return "long[][]";
        }
        if (type == long[].class) {
            field.set(target, flattenJudgeTable(table));
            return "long[]";
        }
        throw new IllegalStateException("Unsupported judge table field type: "
                + fieldName + "=" + type.getName());
    }

    private static long[][] copyJudgeTable(long[][] source) {
        long[][] copy = new long[source.length][];
        for (int i = 0; i < source.length; i++) {
            copy[i] = source[i].clone();
        }
        return copy;
    }

    private static long[] flattenJudgeTable(long[][] source) {
        long[] out = new long[source.length * 2];
        for (int i = 0; i < source.length; i++) {
            out[i * 2] = source[i][0];
            out[i * 2 + 1] = source[i][1];
        }
        return out;
    }

    private static long minJudgeStart(long[][] table) {
        long value = 0L;
        for (long[] row : table) {
            if (row != null && row.length > 0) value = Math.min(value, row[0]);
        }
        return value;
    }

    private static long maxJudgeEnd(long[][] table) {
        long value = 0L;
        for (long[] row : table) {
            if (row != null && row.length > 1) value = Math.max(value, row[1]);
        }
        return value;
    }

    private static PlaySkin minimalPlaySkin() throws Exception {
        PlaySkin skin = UnsafeAccess.allocate(PlaySkin.class);
        UnsafeAccess.setField(skin, "judgetimer", 1);
        UnsafeAccess.setField(skin, "noteExpansionRate", new int[]{100, 100});
        UnsafeAccess.setField(skin, "pomyu", new PomyuCharaProcessor());
        UnsafeAccess.setField(skin, "customTimers", new IntMap<>());
        UnsafeAccess.setField(skin, "customEvents", new IntMap<>());
        return skin;
    }

    private static void setVirtualTime(TimerManager timer, long timeUs) throws Exception {
        UnsafeAccess.setField(timer, "nowmicrotime", Math.max(0L, timeUs));
    }

    private static DriveSummary driveNativeReplay(ReplayData replayData, TimerManager timer,
                                                  BMSPlayerInputProcessor input, JudgeManager judge,
                                                  BMSPlayer player, BMSModel model, PlayerConfig playerConfig,
                                                  PlayerRuntimeConfig runtimePlayerConfig, long tickUs,
                                                  long[] capturedTickUs, boolean eventUpdatesEnabled,
                                                  boolean traceJudgeDeltas, int traceDeltaLimit) throws Exception {
        DriveSummary drive = new DriveSummary();
        drive.ran = true;
        drive.driverTickUs = tickUs;
        drive.eventUpdatesEnabled = eventUpdatesEnabled;
        drive.traceJudgeDeltas = traceJudgeDeltas;
        drive.traceDeltaLimit = Math.max(0, traceDeltaLimit);

        KeyInputLog[] logs = replayData.keylog == null ? KeyInputLog.EMPTYARRAY : replayData.keylog;
        drive.keylogCount = logs.length;
        populateReplayInputTrace(drive, logs);
        drive.startTimeUs = 0L;
        long lastLogTimeUs = logs.length == 0 ? 0L : Math.max(0L, logs[logs.length - 1].getTime());
        long lastNoteTimeUs = Math.max(0L, model.getLastNoteMilliTime() * 1000L);
        drive.endTimeUs = Math.max(lastLogTimeUs, lastNoteTimeUs) + 5_000_000L;

        int index = 0;
        long previousUpdateUs = Long.MIN_VALUE;
        long maxSilentGapUs = 0L;
        initializeJudgeTrace(drive, 0L, judge, player);

        if (capturedTickUs != null && capturedTickUs.length > 0) {
            drive.tickSource = "capture_events_judge_update_tick";
            drive.capturedTickCount = capturedTickUs.length;
            drive.endTimeUs = Math.max(0L, capturedTickUs[capturedTickUs.length - 1]);
            for (long tick : capturedTickUs) {
                long updateUs = Math.max(0L, tick);
                index = applyReplayEventsUntil(logs, index, input, updateUs, drive);
                setVirtualTime(timer, updateUs);
                if (previousUpdateUs != Long.MIN_VALUE) {
                    maxSilentGapUs = Math.max(maxSilentGapUs, updateUs - previousUpdateUs);
                }
                previousUpdateUs = updateUs;
                judge.update(updateUs);
                drive.judgeUpdateCount++;
                drive.tickUpdateCount++;
                recordJudgeTraceDelta(drive, updateUs, judge, player);
            }

            drive.replayEventsAfterCaptureEnd = logs.length - index;
        } else {
            drive.tickSource = "fixed_interval_fallback";
            long nextTickUs = 0L;
            if (eventUpdatesEnabled) {
                drive.tickSource = "fixed_interval_with_replay_event_updates";
            }
            while (index < logs.length || nextTickUs <= drive.endTimeUs) {
                long nextEventUs = index < logs.length ? Math.max(0L, logs[index].getTime()) : Long.MAX_VALUE;
                long updateUs = eventUpdatesEnabled ? Math.min(nextEventUs, nextTickUs) : nextTickUs;
                if (updateUs == Long.MAX_VALUE) {
                    break;
                }

                int beforeIndex = index;
                index = applyReplayEventsUntil(logs, index, input, updateUs, drive);
                if (index > beforeIndex) {
                    drive.eventUpdateCount++;
                } else {
                    drive.tickUpdateCount++;
                }

                setVirtualTime(timer, updateUs);
                if (previousUpdateUs != Long.MIN_VALUE) {
                    maxSilentGapUs = Math.max(maxSilentGapUs, updateUs - previousUpdateUs);
                }
                previousUpdateUs = updateUs;

                judge.update(updateUs);
                drive.judgeUpdateCount++;
                recordJudgeTraceDelta(drive, updateUs, judge, player);

                if (nextTickUs <= updateUs) {
                    nextTickUs = updateUs + tickUs;
                }
                if (!eventUpdatesEnabled && nextEventUs == Long.MAX_VALUE && nextTickUs > drive.endTimeUs) {
                    break;
                }
            }

            setVirtualTime(timer, drive.endTimeUs);
            judge.update(drive.endTimeUs);
            drive.judgeUpdateCount++;
            drive.tickUpdateCount++;
            recordJudgeTraceDelta(drive, drive.endTimeUs, judge, player);
        }
        drive.maxUpdateGapUs = maxSilentGapUs;

        drive.noteEnd = player.isNoteEnd();
        drive.gaugeAutoShift = runtimePlayerConfig.gaugeAutoShift;
        drive.bottomShiftableGauge = runtimePlayerConfig.bottomShiftableGauge;
        drive.playerConfigLoaded = runtimePlayerConfig.loaded;
        drive.systemConfigSource = runtimePlayerConfig.systemConfigPath;
        drive.playerConfigSource = runtimePlayerConfig.playerConfigPath;
        drive.playerConfigValueSource = runtimePlayerConfig.source;
        drive.playerConfigSnapshotPresent = runtimePlayerConfig.snapshotPresent;
        drive.playerConfigSnapshotAppliedFields = runtimePlayerConfig.snapshotAppliedFields;
        drive.playerConfigSnapshotErrorCount = runtimePlayerConfig.snapshotErrorCount;
        drive.playerConfigSnapshotFirstError = runtimePlayerConfig.snapshotFirstError;
        applyGaugeAutoShift(player, playerConfig, drive);
        populateDriveSummary(drive, judge, player, model);
        return drive;
    }

    private static void applyGaugeAutoShift(BMSPlayer player, PlayerConfig playerConfig, DriveSummary drive) {
        GrooveGauge gauge = player.getGauge();
        if (gauge == null || playerConfig == null) {
            return;
        }
        int beforeType = gauge.getType();
        int gas = playerConfig.getGaugeAutoShift();
        int bottom = playerConfig.getBottomShiftableGauge();
        drive.gaugeAutoShift = gas;
        drive.bottomShiftableGauge = bottom;
        drive.gaugeTypeBeforeAutoShift = beforeType;

        if (gas == PlayerConfig.GAUGEAUTOSHIFT_BESTCLEAR || gas == PlayerConfig.GAUGEAUTOSHIFT_SELECT_TO_UNDER) {
            int upperExclusive;
            if (gas == PlayerConfig.GAUGEAUTOSHIFT_BESTCLEAR) {
                upperExclusive = gauge.getType() >= GrooveGauge.CLASS ? 9 : 6;
            } else if (gauge.isCourseGauge()) {
                upperExclusive = Math.min(Math.max(playerConfig.getGauge(), GrooveGauge.NORMAL)
                        + GrooveGauge.CLASS - GrooveGauge.NORMAL, GrooveGauge.EXHARDCLASS) + 1;
            } else {
                upperExclusive = playerConfig.getGauge() + 1;
            }

            int selected = gauge.isCourseGauge()
                    ? GrooveGauge.CLASS
                    : (gauge.getType() < bottom ? gauge.getType() : bottom);
            upperExclusive = Math.min(Math.max(upperExclusive, 0), gauge.getGaugeTypeLength());
            selected = Math.min(Math.max(selected, 0), Math.max(0, gauge.getGaugeTypeLength() - 1));
            int start = selected;
            for (int i = start; i < upperExclusive; i++) {
                GrooveGauge.Gauge candidate = gauge.getGauge(i);
                if (candidate.getValue() > 0.0f && candidate.isQualified()) {
                    selected = i;
                }
            }
            gauge.setType(selected);
            drive.gaugeAutoShiftApplied = selected != beforeType;
            return;
        }

        if (gauge.getValue() == 0.0f && gas == PlayerConfig.GAUGEAUTOSHIFT_SURVIVAL_TO_GROOVE
                && !gauge.isCourseGauge()) {
            gauge.setType(GrooveGauge.NORMAL);
            drive.gaugeAutoShiftApplied = gauge.getType() != beforeType;
        }
    }

    private static int applyReplayEventsUntil(KeyInputLog[] logs, int index, BMSPlayerInputProcessor input,
                                              long updateUs, DriveSummary drive) {
        while (index < logs.length && Math.max(0L, logs[index].getTime()) <= updateUs) {
            KeyInputLog log = logs[index++];
            int keycode = log.getKeycode();
            if (keycode >= 0 && keycode < BMSPlayerInputProcessor.KEYSTATE_SIZE) {
                input.setKeyState(keycode, log.isPressed(), Math.max(0L, log.getTime()));
                drive.replayEventsApplied++;
                if (log.isPressed()) {
                    drive.keyDownEventsApplied++;
                } else {
                    drive.keyUpEventsApplied++;
                }
            } else {
                drive.invalidKeyEvents++;
            }
        }
        return index;
    }

    private static void initializeJudgeTrace(DriveSummary drive, long tickUs, JudgeManager judge, BMSPlayer player) {
        if (!drive.traceJudgeDeltas) {
            return;
        }
        JudgeSnapshot snapshot = JudgeSnapshot.capture(tickUs, judge, player);
        drive.traceInitialSnapshot = snapshot;
        drive.tracePreviousSnapshot = snapshot;
        drive.traceFinalSnapshot = snapshot;
    }

    private static void recordJudgeTraceDelta(DriveSummary drive, long tickUs, JudgeManager judge, BMSPlayer player) {
        if (!drive.traceJudgeDeltas) {
            return;
        }
        JudgeSnapshot current = JudgeSnapshot.capture(tickUs, judge, player);
        if (drive.tracePreviousSnapshot == null) {
            drive.traceInitialSnapshot = current;
            drive.tracePreviousSnapshot = current;
            drive.traceFinalSnapshot = current;
            return;
        }
        JudgeDelta delta = JudgeDelta.between(
                drive.judgeDeltaTrace.size() + drive.traceDeltaDropped + 1,
                drive.tracePreviousSnapshot, current);
        if (delta.changed()) {
            if (drive.judgeDeltaTrace.size() < drive.traceDeltaLimit) {
                drive.judgeDeltaTrace.add(delta);
            } else {
                drive.traceDeltaDropped++;
            }
        }
        drive.tracePreviousSnapshot = current;
        drive.traceFinalSnapshot = current;
    }

    private static void populateReplayInputTrace(DriveSummary drive, KeyInputLog[] logs) {
        if (!drive.traceJudgeDeltas) {
            return;
        }
        for (int i = 0; i < logs.length; i++) {
            KeyInputLog log = logs[i];
            drive.replayInputTrace.add(new ReplayInputTraceEvent(
                    i, Math.max(0L, log.getTime()), log.getKeycode(), log.isPressed()));
        }
    }

    private static void populateDriveSummary(DriveSummary drive, JudgeManager judge, BMSPlayer player,
                                             BMSModel model) {
        ScoreData score = judge.getScoreData();
        drive.modelTotalNotes = model.getTotalNotes();
        drive.noteEnd = player.isNoteEnd();
        drive.pastNotes = player.getPastNotes();
        if (score != null) {
            drive.scoreNotes = score.getNotes();
            drive.passnotes = score.getPassnotes();
            drive.exscore = score.getExscore();
            drive.maxcombo = score.getCombo();
            drive.scoreMinbp = score.getMinbp();
            drive.scoreClear = score.getClear();
            drive.scoreGauge = score.getGauge();
            drive.judgePg = score.getJudgeCount(0);
            drive.judgeGr = score.getJudgeCount(1);
            drive.judgeGd = score.getJudgeCount(2);
            drive.judgeBd = score.getJudgeCount(3);
            drive.judgePr = score.getJudgeCount(4);
            drive.judgeMs = score.getJudgeCount(5);
            drive.judgePgEarly = score.getJudgeCount(0, true);
            drive.judgePgLate = score.getJudgeCount(0, false);
            drive.judgeGrEarly = score.getJudgeCount(1, true);
            drive.judgeGrLate = score.getJudgeCount(1, false);
            drive.judgeGdEarly = score.getJudgeCount(2, true);
            drive.judgeGdLate = score.getJudgeCount(2, false);
            drive.judgeBdEarly = score.getJudgeCount(3, true);
            drive.judgeBdLate = score.getJudgeCount(3, false);
            drive.judgePrEarly = score.getJudgeCount(4, true);
            drive.judgePrLate = score.getJudgeCount(4, false);
            drive.judgeMsEarly = score.getJudgeCount(5, true);
            drive.judgeMsLate = score.getJudgeCount(5, false);
        }
        drive.unjudgedNotes = Math.max(0, drive.scoreNotes - drive.passnotes);
        drive.computedMinbp = drive.judgeBd + drive.judgePr + drive.judgeMs + drive.unjudgedNotes;
        drive.totalJudgeEvents = drive.judgePg + drive.judgeGr + drive.judgeGd
                + drive.judgeBd + drive.judgePr + drive.judgeMs;
        if (player.getGauge() != null) {
            drive.gaugePresent = true;
            drive.gaugeType = player.getGauge().getType();
            drive.gaugeValue = player.getGauge().getValue();
            drive.gaugeValueBits = Float.floatToIntBits(drive.gaugeValue);
            drive.gaugeTypeLength = player.getGauge().getGaugeTypeLength();
            drive.computedScoreGauge = player.getGauge().isTypeChanged() ? -1 : player.getGauge().getType();
            drive.selectedGaugeQualified = player.getGauge().isQualified();
            ClearType clearType = drive.noteEnd && drive.selectedGaugeQualified
                    ? player.getGauge().getClearType()
                    : ClearType.Failed;
            if (clearType != null) {
                drive.clearId = clearType.id;
                drive.clearName = clearType.name();
            }
            drive.gaugeValues = new float[drive.gaugeTypeLength];
            drive.gaugeValueBitsByType = new int[drive.gaugeTypeLength];
            drive.gaugeClearIds = new int[drive.gaugeTypeLength];
            drive.gaugeClearNames = new String[drive.gaugeTypeLength];
            for (int i = 0; i < drive.gaugeTypeLength; i++) {
                drive.gaugeValues[i] = player.getGauge().getValue(i);
                drive.gaugeValueBitsByType[i] = Float.floatToIntBits(drive.gaugeValues[i]);
                ClearType type = ClearType.getClearTypeByGauge(i);
                drive.gaugeClearIds[i] = type == null ? -1 : type.id;
                drive.gaugeClearNames[i] = type == null ? "" : type.name();
            }
        }
    }

    private static ObjectNode compareOfficialResult(JsonNode requestJson, Path requestBase, DriveSummary drive) {
        ObjectNode comparison = JSON.createObjectNode();
        ArrayNode mismatches = comparison.putArray("mismatches");
        String officialPathText = text(requestJson, "official_result_file");
        comparison.put("official_result_file", officialPathText);
        if (officialPathText.isEmpty()) {
            comparison.put("present", false);
            comparison.put("core_equal", false);
            comparison.put("reason", "official_result_file is missing from request");
            return comparison;
        }

        Path officialPath = resolvePath(officialPathText, requestBase);
        comparison.put("official_result_file_resolved", officialPath.toString());
        if (!Files.exists(officialPath)) {
            comparison.put("present", false);
            comparison.put("core_equal", false);
            comparison.put("reason", "official_result_file does not exist");
            return comparison;
        }

        try {
            JsonNode official = JSON.readTree(officialPath.toFile());
            comparison.put("present", true);
            comparison.put("official_rule", text(official, "rule"));
            comparison.put("official_judge_algorithm", text(official, "judge_algorithm"));
            comparison.put("driver_rule", "oraja");
            comparison.put("driver_judge_algorithm", "native_judgemanager");
            compareOfficialInt(mismatches, "notes", intValue(official, "notes", -1), drive.scoreNotes);
            compareOfficialInt(mismatches, "passnotes", intValue(official, "passnotes", -1), drive.passnotes);
            compareOfficialInt(mismatches, "exscore", intValue(official, "exscore", -1), drive.exscore);
            compareOfficialInt(mismatches, "maxcombo", intValue(official, "maxcombo", -1), drive.maxcombo);
            compareOfficialInt(mismatches, "minbp", intValue(official, "minbp", -1), drive.computedMinbp);
            compareOfficialInt(mismatches, "clear", intValue(official, "clear", -1), drive.clearId);
            compareOfficialInt(mismatches, "gauge", intValue(official, "gauge", -1), drive.computedScoreGauge);
            JsonNode counts = official.get("judge_counts");
            compareJudgeCount(mismatches, counts, "pg", drive.judgePg, drive.judgePgEarly, drive.judgePgLate);
            compareJudgeCount(mismatches, counts, "gr", drive.judgeGr, drive.judgeGrEarly, drive.judgeGrLate);
            compareJudgeCount(mismatches, counts, "gd", drive.judgeGd, drive.judgeGdEarly, drive.judgeGdLate);
            compareJudgeCount(mismatches, counts, "bd", drive.judgeBd, drive.judgeBdEarly, drive.judgeBdLate);
            compareJudgeCount(mismatches, counts, "pr", drive.judgePr, drive.judgePrEarly, drive.judgePrLate);
            compareJudgeCount(mismatches, counts, "ms", drive.judgeMs, drive.judgeMsEarly, drive.judgeMsLate);
            comparison.set("official_gauge_comparison",
                    compareOfficialGaugeEvents(requestJson, requestBase, mismatches, drive));
            comparison.put("core_equal", mismatches.size() == 0);
            comparison.set("official_core", officialCore(official));
            comparison.set("driver_core", drive.coreJson());
        } catch (Exception e) {
            comparison.put("present", true);
            comparison.put("core_equal", false);
            comparison.put("reason", "failed to compare official result: " + e.getClass().getName() + ": " + nullToEmpty(e.getMessage()));
        }
        return comparison;
    }

    private static ObjectNode compareOfficialGaugeEvents(JsonNode requestJson, Path requestBase,
                                                         ArrayNode mismatches, DriveSummary drive) {
        ObjectNode node = JSON.createObjectNode();
        String gaugePathText = text(requestJson, "official_gauge_events_file");
        node.put("official_gauge_events_file", gaugePathText);
        if (gaugePathText.isEmpty()) {
            node.put("present", false);
            node.put("reason", "official_gauge_events_file is missing from request");
            return node;
        }
        Path gaugePath = resolvePath(gaugePathText, requestBase);
        node.put("official_gauge_events_file_resolved", gaugePath.toString());
        if (!Files.exists(gaugePath)) {
            node.put("present", false);
            node.put("reason", "official_gauge_events_file does not exist");
            return node;
        }
        try {
            JsonNode gauge = JSON.readTree(gaugePath.toFile());
            node.put("present", true);
            int officialType = intValue(gauge, "final_type", -1);
            int officialSelectedBits = intValue(gauge, "final_selected_value_bits", Integer.MIN_VALUE);
            String officialValuesBits = text(gauge, "final_values_bits_csv");
            String driverValuesBits = drive.gaugeValueBitsCsv();
            node.put("official_final_type", officialType);
            node.put("driver_final_type", drive.gaugeType);
            node.put("official_final_selected_value_bits", officialSelectedBits);
            node.put("driver_final_selected_value_bits", drive.gaugeValueBits);
            node.put("official_final_values_bits_csv", officialValuesBits);
            node.put("driver_final_values_bits_csv", driverValuesBits);
            node.put("final_type_equal", officialType == drive.gaugeType);
            node.put("final_selected_value_bits_equal", officialSelectedBits == drive.gaugeValueBits);
            node.put("final_values_bits_equal", officialValuesBits.equals(driverValuesBits));
            compareOfficialInt(mismatches, "gauge_events.final_type", officialType, drive.gaugeType);
            compareOfficialInt(mismatches, "gauge_events.final_selected_value_bits",
                    officialSelectedBits, drive.gaugeValueBits);
            if (!officialValuesBits.equals(driverValuesBits)) {
                ObjectNode mismatch = mismatches.addObject();
                mismatch.put("field", "gauge_events.final_values_bits_csv");
                mismatch.put("official", officialValuesBits);
                mismatch.put("driver", driverValuesBits);
            }
        } catch (Exception e) {
            node.put("present", true);
            node.put("reason", "failed to compare official gauge events: "
                    + e.getClass().getName() + ": " + nullToEmpty(e.getMessage()));
        }
        return node;
    }

    private static void compareOfficialInt(ArrayNode mismatches, String field, int official, int driver) {
        if (official != driver) {
            ObjectNode mismatch = mismatches.addObject();
            mismatch.put("field", field);
            mismatch.put("official", official);
            mismatch.put("driver", driver);
        }
    }

    private static void compareJudgeCount(ArrayNode mismatches, JsonNode counts, String name,
                                          int total, int early, int late) {
        JsonNode node = counts == null ? null : counts.get(name);
        compareOfficialInt(mismatches, "judge_counts." + name + ".total",
                intValue(node, "total", -1), total);
        compareOfficialInt(mismatches, "judge_counts." + name + ".early",
                intValue(node, "early", -1), early);
        compareOfficialInt(mismatches, "judge_counts." + name + ".late",
                intValue(node, "late", -1), late);
    }

    private static ObjectNode officialCore(JsonNode official) {
        ObjectNode node = JSON.createObjectNode();
        node.put("notes", intValue(official, "notes", -1));
        node.put("passnotes", intValue(official, "passnotes", -1));
        node.put("exscore", intValue(official, "exscore", -1));
        node.put("maxcombo", intValue(official, "maxcombo", -1));
        node.put("minbp", intValue(official, "minbp", -1));
        node.put("clear", intValue(official, "clear", -1));
        node.put("gauge", intValue(official, "gauge", -1));
        node.set("judge_counts", official.get("judge_counts"));
        return node;
    }

    private static ObjectNode replayJsonFromRequest(JsonNode requestJson) {
        ObjectNode node = JSON.createObjectNode();
        node.put("schema_version", "oraja_replay_data.embedded_request.v1");
        node.put("source", "native_recalc_request.replay_keyinput");
        node.put("player", text(requestJson, "replay_player"));
        node.put("sha256", text(requestJson, "replay_chart_sha256"));
        node.put("mode", intValue(requestJson, "replay_mode", 0));
        node.put("keyinput", text(requestJson, "replay_keyinput"));
        node.put("gauge", intValue(requestJson, "replay_gauge", 0));
        node.put("date", longValue(requestJson, "replay_date", 0L));
        node.put("seven_to_nine_pattern", intValue(requestJson, "replay_seven_to_nine_pattern", 0));
        node.put("randomoption", intValue(requestJson, "replay_randomoption", 0));
        node.put("randomoptionseed", longValue(requestJson, "replay_randomoptionseed", -1L));
        node.put("randomoption2", intValue(requestJson, "replay_randomoption2", 0));
        node.put("randomoption2seed", longValue(requestJson, "replay_randomoption2seed", -1L));
        node.put("doubleoption", intValue(requestJson, "replay_doubleoption", 0));
        node.putArray("rand");
        node.putArray("lane_shuffle_pattern");
        node.putArray("pattern");
        return node;
    }

    private static void applyReplayOptions(PlayerConfig playerConfig, ReplayData replayData) {
        playerConfig.setGauge(replayData.gauge);
        playerConfig.setRandom(replayData.randomoption);
        playerConfig.setRandom2(replayData.randomoption2);
        playerConfig.setDoubleoption(replayData.doubleoption);
        playerConfig.setSevenToNinePattern(replayData.sevenToNinePattern);
    }

    private static PlayerRuntimeConfig readRuntimePlayerConfig(Path beatorajaHome, JsonNode requestJson, ArrayNode failures) {
        PlayerRuntimeConfig config = new PlayerRuntimeConfig();
        int requestGaugeAutoShift = intValue(requestJson, "player_gauge_auto_shift", Integer.MIN_VALUE);
        if (requestGaugeAutoShift >= 0) {
            config.gaugeAutoShift = requestGaugeAutoShift;
            config.bottomShiftableGauge = Math.max(0, intValue(requestJson, "player_bottom_shiftable_gauge", 0));
            config.loaded = true;
            config.systemConfigPath = "request";
            config.playerConfigPath = "request:" + text(requestJson, "player_config_capture_source");
            config.source = "request_play_time_player_config";
            return config;
        }
        Path sysConfigPath = beatorajaHome.resolve("config_sys.json").toAbsolutePath().normalize();
        config.systemConfigPath = sysConfigPath.toString();
        try {
            if (!Files.exists(sysConfigPath)) {
                failures.add("config_sys.json not found for gaugeAutoShift: " + sysConfigPath);
                return config;
            }
            JsonNode sys = JSON.readTree(sysConfigPath.toFile());
            String playerPath = textOr(sys, "playerpath", "player");
            String playerName = textOr(sys, "playername", "");
            if (playerName.isEmpty()) {
                failures.add("config_sys.json playername is empty; cannot load gaugeAutoShift");
                return config;
            }
            Path playerConfigPath = beatorajaHome.resolve(playerPath).resolve(playerName)
                    .resolve("config_player.json").toAbsolutePath().normalize();
            config.playerConfigPath = playerConfigPath.toString();
            if (!Files.exists(playerConfigPath)) {
                failures.add("active config_player.json not found for gaugeAutoShift: " + playerConfigPath);
                return config;
            }
            JsonNode player = JSON.readTree(playerConfigPath.toFile());
            config.gaugeAutoShift = intValue(player, "gaugeAutoShift", PlayerConfig.GAUGEAUTOSHIFT_NONE);
            config.bottomShiftableGauge = intValue(player, "bottomShiftableGauge", 0);
            config.loaded = true;
            config.source = "active_config_file";
        } catch (Throwable t) {
            failures.add("failed to load active player gaugeAutoShift config: "
                    + t.getClass().getName() + ": " + nullToEmpty(t.getMessage()));
        }
        return config;
    }

    private static PlayerConfig minimalPlayerConfig(ReplayData replayData, PlayerRuntimeConfig runtimeConfig,
                                                    JsonNode requestJson, ArrayNode failures) throws Exception {
        PlayerConfig playerConfig = UnsafeAccess.allocate(PlayerConfig.class);
        UnsafeAccess.setField(playerConfig, "name", "HEADLESS");
        UnsafeAccess.setField(playerConfig, "chartReplicationMode", "RIVALCHART");
        UnsafeAccess.setField(playerConfig, "targetid", "MAX");
        UnsafeAccess.setField(playerConfig, "targetlist", new String[0]);
        UnsafeAccess.setField(playerConfig, "misslayerDuration", 500);
        UnsafeAccess.setField(playerConfig, "lnmode", 0);
        UnsafeAccess.setField(playerConfig, "scrollMode", 0);
        UnsafeAccess.setField(playerConfig, "scrollSection", 4);
        UnsafeAccess.setField(playerConfig, "scrollRate", 0.5d);
        UnsafeAccess.setField(playerConfig, "longnoteMode", 0);
        UnsafeAccess.setField(playerConfig, "longnoteRate", 1.0d);
        UnsafeAccess.setField(playerConfig, "customJudge", false);
        UnsafeAccess.setField(playerConfig, "keyJudgeWindowRatePerfectGreat", 400);
        UnsafeAccess.setField(playerConfig, "keyJudgeWindowRateGreat", 400);
        UnsafeAccess.setField(playerConfig, "keyJudgeWindowRateGood", 100);
        UnsafeAccess.setField(playerConfig, "scratchJudgeWindowRatePerfectGreat", 400);
        UnsafeAccess.setField(playerConfig, "scratchJudgeWindowRateGreat", 400);
        UnsafeAccess.setField(playerConfig, "scratchJudgeWindowRateGood", 100);
        UnsafeAccess.setField(playerConfig, "mineMode", 0);
        UnsafeAccess.setField(playerConfig, "bpmguide", false);
        UnsafeAccess.setField(playerConfig, "extranoteType", 0);
        UnsafeAccess.setField(playerConfig, "extranoteDepth", 0);
        UnsafeAccess.setField(playerConfig, "extranoteScratch", false);
        UnsafeAccess.setField(playerConfig, "hranThresholdBPM", 120);
        UnsafeAccess.setField(playerConfig, "gaugeAutoShift", runtimeConfig.gaugeAutoShift);
        UnsafeAccess.setField(playerConfig, "bottomShiftableGauge", runtimeConfig.bottomShiftableGauge);
        UnsafeAccess.setField(playerConfig, "sevenToNineType", 0);
        UnsafeAccess.setField(playerConfig, "exitPressDuration", 1000);
        UnsafeAccess.setField(playerConfig, "isGuideSE", false);
        UnsafeAccess.setField(playerConfig, "isWindowHold", false);
        UnsafeAccess.setField(playerConfig, "isRandomSelect", false);
        UnsafeAccess.setField(playerConfig, "mode5", new PlayModeConfig(Mode.BEAT_5K));
        UnsafeAccess.setField(playerConfig, "mode7", new PlayModeConfig(Mode.BEAT_7K));
        UnsafeAccess.setField(playerConfig, "mode10", new PlayModeConfig(Mode.BEAT_10K));
        UnsafeAccess.setField(playerConfig, "mode14", new PlayModeConfig(Mode.BEAT_14K));
        UnsafeAccess.setField(playerConfig, "mode9", new PlayModeConfig(Mode.POPN_9K));
        UnsafeAccess.setField(playerConfig, "mode24", new PlayModeConfig(Mode.KEYBOARD_24K));
        UnsafeAccess.setField(playerConfig, "mode24double", new PlayModeConfig(Mode.KEYBOARD_24K_DOUBLE));
        UnsafeAccess.setField(playerConfig, "chartPreview", true);
        UnsafeAccess.setField(playerConfig, "musicselectinput", 0);
        UnsafeAccess.setField(playerConfig, "enableRequest", false);
        UnsafeAccess.setField(playerConfig, "notifyRequest", false);
        UnsafeAccess.setField(playerConfig, "maxRequestCount", 30);
        applyPlayerConfigSnapshot(playerConfig, requestJson.get("player_config_snapshot"), runtimeConfig, failures);
        applyReplayOptions(playerConfig, replayData);
        return playerConfig;
    }

    private static void applyPlayerConfigSnapshot(PlayerConfig playerConfig, JsonNode snapshot,
                                                  PlayerRuntimeConfig runtimeConfig, ArrayNode failures) {
        runtimeConfig.snapshotPresent = snapshot != null && snapshot.isObject();
        if (!runtimeConfig.snapshotPresent) return;
        snapshot.fields().forEachRemaining(entry -> {
            try {
                if (applyPlayerConfigSnapshotField(playerConfig, entry.getKey(), entry.getValue())) {
                    runtimeConfig.snapshotAppliedFields++;
                }
            } catch (Throwable t) {
                runtimeConfig.snapshotErrorCount++;
                if (runtimeConfig.snapshotFirstError.isEmpty()) {
                    runtimeConfig.snapshotFirstError = entry.getKey() + ":" + t.getClass().getName()
                            + ":" + nullToEmpty(t.getMessage());
                }
            }
        });
        if (runtimeConfig.snapshotAppliedFields <= 0) {
            failures.add("player_config_snapshot was present but no fields were applied");
        }
    }

    private static boolean applyPlayerConfigSnapshotField(PlayerConfig playerConfig, String name, JsonNode value)
            throws Exception {
        if (name == null || name.isEmpty() || value == null || value.isNull()) return false;
        Field field = UnsafeAccess.findField(playerConfig.getClass(), name);
        field.setAccessible(true);
        Class<?> type = field.getType();
        if (type == int.class) {
            if (!value.isNumber()) return false;
            field.setInt(playerConfig, value.asInt());
            return true;
        }
        if (type == long.class) {
            if (!value.isNumber()) return false;
            field.setLong(playerConfig, value.asLong());
            return true;
        }
        if (type == double.class) {
            if (!value.isNumber()) return false;
            field.setDouble(playerConfig, value.asDouble());
            return true;
        }
        if (type == float.class) {
            if (!value.isNumber()) return false;
            field.setFloat(playerConfig, (float) value.asDouble());
            return true;
        }
        if (type == boolean.class) {
            if (!value.isBoolean()) return false;
            field.setBoolean(playerConfig, value.asBoolean());
            return true;
        }
        if (type == String.class) {
            if (!value.isTextual()) return false;
            field.set(playerConfig, value.asText());
            return true;
        }
        if (type == int[].class) {
            if (!value.isArray()) return false;
            field.set(playerConfig, intArray(value));
            return true;
        }
        if (type == String[].class) {
            if (!value.isArray()) return false;
            String[] values = new String[value.size()];
            for (int i = 0; i < values.length; i++) {
                JsonNode item = value.get(i);
                values[i] = item == null || item.isNull() ? "" : item.asText();
            }
            field.set(playerConfig, values);
            return true;
        }
        if (type == boolean[].class) {
            if (!value.isArray()) return false;
            boolean[] values = new boolean[value.size()];
            for (int i = 0; i < values.length; i++) values[i] = value.get(i).asBoolean(false);
            field.set(playerConfig, values);
            return true;
        }
        if (type.isEnum()) {
            if (!value.isTextual()) return false;
            @SuppressWarnings({"unchecked", "rawtypes"})
            Enum<?> enumValue = Enum.valueOf((Class<? extends Enum>) type.asSubclass(Enum.class), value.asText());
            field.set(playerConfig, enumValue);
            return true;
        }
        return false;
    }

    private static ReplayData reconstructReplayData(JsonNode replayJson, ArrayNode failures) {
        ReplayData replay = new ReplayData();
        replay.player = text(replayJson, "player");
        replay.sha256 = text(replayJson, "sha256");
        replay.mode = intValue(replayJson, "mode", 0);
        replay.keyinput = text(replayJson, "keyinput");
        replay.gauge = intValue(replayJson, "gauge", 0);
        replay.date = longValue(replayJson, "date", 0L);
        replay.sevenToNinePattern = intValue(replayJson, "seven_to_nine_pattern", 0);
        replay.randomoption = intValue(replayJson, "randomoption", 0);
        replay.randomoptionseed = longValue(replayJson, "randomoptionseed", -1L);
        replay.randomoption2 = intValue(replayJson, "randomoption2", 0);
        replay.randomoption2seed = longValue(replayJson, "randomoption2seed", -1L);
        replay.doubleoption = intValue(replayJson, "doubleoption", 0);
        replay.keylog = reconstructKeyInputLogs(replayJson, failures);
        replay.rand = intArray(replayJson.get("rand"));
        replay.laneShufflePattern = int2dArray(replayJson.get("lane_shuffle_pattern"));
        replay.pattern = reconstructPatterns(replayJson.get("pattern"), failures);
        replay.config = new PlayConfig();
        replay.config.validate();
        replay.validate();
        if (replay.keylog == null) {
            replay.keylog = KeyInputLog.EMPTYARRAY;
        }
        return replay;
    }

    private static KeyInputLog[] reconstructKeyInputLogs(JsonNode replayJson, ArrayNode failures) {
        JsonNode keylog = replayJson.get("keylog");
        if (keylog == null || !keylog.isArray()) {
            if (text(replayJson, "keyinput").isEmpty()) {
                failures.add("replay keylog array is missing and keyinput is empty");
            }
            return new KeyInputLog[0];
        }
        KeyInputLog[] logs = new KeyInputLog[keylog.size()];
        for (int i = 0; i < keylog.size(); i++) {
            JsonNode entry = keylog.get(i);
            logs[i] = new KeyInputLog(
                    longValue(entry, "time", Long.MIN_VALUE),
                    intValue(entry, "keycode", Integer.MIN_VALUE),
                    boolValue(entry, "pressed", false));
        }
        return logs;
    }

    private static PatternModifyLog[] reconstructPatterns(JsonNode patterns, ArrayNode failures) {
        if (patterns == null || !patterns.isArray() || patterns.size() == 0) {
            return PatternModifyLog.EMPTYARRAY;
        }
        PatternModifyLog[] out = new PatternModifyLog[patterns.size()];
        for (int i = 0; i < patterns.size(); i++) {
            JsonNode item = patterns.get(i);
            JsonNode modify = item.get("modify");
            if (modify == null || !modify.isArray()) {
                failures.add("pattern modify array is missing at index " + i);
                out[i] = new PatternModifyLog();
                continue;
            }
            out[i] = new PatternModifyLog(doubleValue(item, "section", 0.0d), intArray(modify));
        }
        return out;
    }

    private static CaptureSummary readCaptureSummary(Path path) throws IOException {
        CaptureSummary summary = new CaptureSummary();
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.indexOf("\"schema_version\":\"") < 0) {
                    continue;
                }
                if (line.contains("\"post_random_chart_meta.v1\"")) {
                    summary.meta = JSON.readTree(line);
                } else if (line.contains("\"post_random_chart.v1\"")) {
                    JsonNode note = JSON.readTree(line);
                    summary.postRandomNoteCount++;
                    long startUs = longValue(note, "start_us", Long.MIN_VALUE);
                    if (startUs != Long.MIN_VALUE) {
                        summary.uniqueNoteTimes.add(startUs);
                    }
                    if (boolValue(note, "is_scratch", false)) {
                        summary.scratchNoteCount++;
                    }
                    if (boolValue(note, "is_mine", false)) {
                        summary.mineNoteCount++;
                    }
                    if (boolValue(note, "is_ln_start", false) || boolValue(note, "is_ln_end", false)) {
                        summary.longNoteEdgeCount++;
                    }
                } else if (line.contains("\"judge_update_tick.v1\"")) {
                    summary.judgeUpdateTickCount++;
                    JsonNode tick = JSON.readTree(line);
                    long playTimeUs = longValue(tick, "play_time_us", Long.MIN_VALUE);
                    if (playTimeUs != Long.MIN_VALUE) {
                        summary.judgeUpdateTicks.add(playTimeUs);
                    }
                }
            }
        }
        return summary;
    }

    private static KeylogSummary summarizeKeylog(KeyInputLog[] logs) {
        KeylogSummary summary = new KeylogSummary();
        KeyInputLog[] safeLogs = logs == null ? KeyInputLog.EMPTYARRAY : logs;
        summary.count = safeLogs.length;
        summary.ordered = true;
        long previous = Long.MIN_VALUE;
        for (int i = 0; i < safeLogs.length; i++) {
            KeyInputLog entry = safeLogs[i];
            long time = entry.getTime();
            boolean pressed = entry.isPressed();
            if (time < previous) {
                summary.ordered = false;
            }
            previous = time;
            if (i == 0) {
                summary.firstTimeUs = time;
            }
            summary.lastTimeUs = time;
            summary.uniqueTimes.add(time);
            if (pressed) {
                summary.keyDownCount++;
            } else {
                summary.keyUpCount++;
            }
        }
        summary.reconstructed = summary.count > 0;
        return summary;
    }

    private static KeylogSummary reconstructKeylog(JsonNode replayJson, ArrayNode failures) {
        KeylogSummary summary = new KeylogSummary();
        JsonNode keylog = replayJson.get("keylog");
        if (keylog == null || !keylog.isArray()) {
            failures.add("replay keylog array is missing");
            return summary;
        }
        summary.count = keylog.size();
        summary.ordered = true;
        long previous = Long.MIN_VALUE;
        for (int i = 0; i < keylog.size(); i++) {
            JsonNode entry = keylog.get(i);
            long time = longValue(entry, "time", Long.MIN_VALUE);
            boolean pressed = boolValue(entry, "pressed", false);
            if (time < previous) {
                summary.ordered = false;
            }
            previous = time;
            if (i == 0) {
                summary.firstTimeUs = time;
            }
            summary.lastTimeUs = time;
            summary.uniqueTimes.add(time);
            if (pressed) {
                summary.keyDownCount++;
            } else {
                summary.keyUpCount++;
            }
        }
        summary.reconstructed = true;
        return summary;
    }

    private static void populateBmsSummary(BmsSummary bms, BMSModel model, PlayerResource resource,
                                           boolean normalized) {
        bms.sha256 = nullToEmpty(model.getSHA256());
        setDecodedText(bms, model.getFullTitle(), model.getPath());
        bms.mode = model.getMode() == null ? "" : model.getMode().name();
        bms.judgeRank = model.getJudgerank();
        bms.total = model.getTotal();
        bms.totalNotes = model.getTotalNotes();
        bms.lnmode = model.getLnmode();
        bms.timelineCount = model.getAllTimeLines() == null ? 0 : model.getAllTimeLines().length;
        bms.lastNoteTimeUs = model.getLastNoteMilliTime() * 1000L;
        bms.marginTimeUs = resource.getMarginTime();
        bms.normalizedByPlayerresourcePipeline = normalized;
    }

    private static int[] intArray(JsonNode node) {
        if (node == null || !node.isArray()) {
            return new int[0];
        }
        int[] out = new int[node.size()];
        for (int i = 0; i < node.size(); i++) {
            out[i] = node.get(i).asInt();
        }
        return out;
    }

    private static void setDecodedText(BmsSummary bms, String decodedTitle, String decodedPath) {
        bms.decodedTitle = nullToEmpty(decodedTitle);
        bms.decodedPath = nullToEmpty(decodedPath);
        bms.title = TextEncodingGuard.sanitize(bms.decodedTitle);
        bms.path = TextEncodingGuard.sanitize(bms.decodedPath);
        bms.textEncodingGuardApplied = !bms.title.equals(bms.decodedTitle) || !bms.path.equals(bms.decodedPath);
        bms.metadataSource = "bms_model";
    }

    private static void applySongDataMetadata(Path beatorajaHome, BmsSummary bms) {
        SongDataMetadata.Metadata metadata = SongDataMetadata.findBySha256(beatorajaHome, bms.sha256);
        bms.metadataSource = metadata.source;
        bms.metadataError = metadata.error;
        if (!metadata.found) {
            return;
        }
        bms.canonicalTitle = metadata.fullTitle();
        bms.canonicalSubtitle = metadata.subtitle;
        bms.canonicalGenre = metadata.genre;
        bms.canonicalArtist = metadata.artist;
        bms.canonicalPath = metadata.path;
        if (!bms.canonicalTitle.isEmpty()) {
            bms.title = bms.canonicalTitle;
        }
        if (!bms.canonicalPath.isEmpty()) {
            bms.path = bms.canonicalPath;
        }
    }

    private static int[][] int2dArray(JsonNode node) {
        if (node == null || !node.isArray()) {
            return new int[0][];
        }
        int[][] out = new int[node.size()][];
        for (int i = 0; i < node.size(); i++) {
            out[i] = intArray(node.get(i));
        }
        return out;
    }

    private static void compareText(ArrayNode failures, String label, String left, String right) {
        if (!nullToEmpty(left).equals(nullToEmpty(right))) {
            failures.add(label + " mismatch: " + left + " / " + right);
        }
    }

    private static void compareInt(ArrayNode failures, String label, int left, int right) {
        if (left != right) {
            failures.add(label + " mismatch: " + left + " / " + right);
        }
    }

    private static Path latestRequest(Path requestDir) throws IOException {
        try (java.util.stream.Stream<Path> stream = Files.list(requestDir)) {
            return stream
                    .filter(p -> p.getFileName().toString().startsWith("native_recalc_request_"))
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .max((a, b) -> Long.compare(lastModified(a), lastModified(b)))
                    .orElseThrow(() -> new IOException("No native_recalc_request_*.json found in " + requestDir));
        }
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return Long.MIN_VALUE;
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
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                out.put(key, args[++i]);
            } else {
                out.put(key, "true");
            }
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

    private static boolean boolOption(Map<String, String> options, String key, boolean fallback) {
        String value = options.get(key);
        return value == null || value.isEmpty() ? fallback : Boolean.parseBoolean(value);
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

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return "";
        }
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText();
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

    private static double doubleValue(JsonNode node, String field, double fallback) {
        if (node == null || node.get(field) == null || node.get(field).isNull()) {
            return fallback;
        }
        return node.get(field).asDouble(fallback);
    }

    private static boolean boolValue(JsonNode node, String field, boolean fallback) {
        if (node == null || node.get(field) == null || node.get(field).isNull()) {
            return fallback;
        }
        return node.get(field).asBoolean(fallback);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static long elapsedMs(long startedNano) {
        return (System.nanoTime() - startedNano) / 1_000_000L;
    }

    private static String timestamp() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date());
    }

    private static String isoNow() {
        return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT).format(new Date());
    }

    private static String safeFile(String value) {
        if (value == null || value.isEmpty()) {
            return "unknown";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.') {
                out.append(c);
            } else {
                out.append('_');
            }
        }
        return out.toString();
    }

    private static final class UnsafeAccess {
        private static final Unsafe UNSAFE = lookupUnsafe();

        private UnsafeAccess() {
        }

        static <T> T allocate(Class<T> type) throws InstantiationException {
            return type.cast(UNSAFE.allocateInstance(type));
        }

        static void setField(Object target, String name, Object value) throws Exception {
            Field field = findField(target.getClass(), name);
            field.setAccessible(true);
            field.set(target, value);
        }

        static Object getField(Object target, String name) throws Exception {
            Field field = findField(target.getClass(), name);
            field.setAccessible(true);
            return field.get(target);
        }

        static void setObjectFieldRaw(Object target, String name, Object value) throws Exception {
            Field field = findField(target.getClass(), name);
            field.setAccessible(true);
            UNSAFE.putObject(target, UNSAFE.objectFieldOffset(field), value);
        }

        static void setFloatFieldRaw(Object target, String name, float value) throws Exception {
            Field field = findField(target.getClass(), name);
            field.setAccessible(true);
            UNSAFE.putFloat(target, UNSAFE.objectFieldOffset(field), value);
        }

        static boolean trySetObjectFieldRaw(Object target, String name, Object value) {
            try {
                setObjectFieldRaw(target, name, value);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        static boolean trySetFloatFieldRaw(Object target, String name, float value) {
            try {
                setFloatFieldRaw(target, name, value);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
            Class<?> current = type;
            while (current != null) {
                try {
                    return current.getDeclaredField(name);
                } catch (NoSuchFieldException e) {
                    current = current.getSuperclass();
                }
            }
            throw new NoSuchFieldException(name + " on " + type.getName());
        }

        private static Unsafe lookupUnsafe() {
            try {
                Field field = Unsafe.class.getDeclaredField("theUnsafe");
                field.setAccessible(true);
                return (Unsafe) field.get(null);
            } catch (Exception e) {
                throw new IllegalStateException("Unsafe is not available", e);
            }
        }
    }

    private static final class NoOpAudioDriver implements AudioDriver {
        @Override
        public void play(String path, float volume, boolean loop) {
        }

        @Override
        public void setVolume(String path, float volume) {
        }

        @Override
        public boolean isPlaying(String path) {
            return false;
        }

        @Override
        public void stop(String path) {
        }

        @Override
        public void dispose(String path) {
        }

        @Override
        public void setModel(BMSModel model) {
        }

        @Override
        public void setAdditionalKeySound(int judge, boolean fast, String path) {
        }

        @Override
        public void abort() {
        }

        @Override
        public float getProgress() {
            return 1.0f;
        }

        @Override
        public void play(Note note, float volume, int pitch) {
        }

        @Override
        public void play(int wav, boolean fast) {
        }

        @Override
        public void stop(Note note) {
        }

        @Override
        public void setVolume(Note note, float volume) {
        }

        @Override
        public void setGlobalPitch(float pitch) {
        }

        @Override
        public float getGlobalPitch() {
            return 1.0f;
        }

        @Override
        public void disposeOld() {
        }

        @Override
        public void dispose() {
        }
    }

    private static final class CaptureSummary {
        JsonNode meta;
        int postRandomNoteCount;
        int judgeUpdateTickCount;
        int scratchNoteCount;
        int mineNoteCount;
        int longNoteEdgeCount;
        final TreeSet<Long> uniqueNoteTimes = new TreeSet<>();
        final ArrayList<Long> judgeUpdateTicks = new ArrayList<>();

        long[] judgeTickArray() {
            long[] out = new long[judgeUpdateTicks.size()];
            for (int i = 0; i < judgeUpdateTicks.size(); i++) {
                out[i] = judgeUpdateTicks.get(i);
            }
            return out;
        }

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("post_random_meta_present", meta != null);
            node.put("post_random_note_count", postRandomNoteCount);
            node.put("judge_update_tick_count", judgeUpdateTickCount);
            node.put("judge_update_tick_time_count", judgeUpdateTicks.size());
            if (!judgeUpdateTicks.isEmpty()) {
                node.put("judge_update_tick_first_us", judgeUpdateTicks.get(0));
                node.put("judge_update_tick_last_us", judgeUpdateTicks.get(judgeUpdateTicks.size() - 1));
            }
            node.put("scratch_note_count", scratchNoteCount);
            node.put("mine_note_count", mineNoteCount);
            node.put("long_note_edge_count", longNoteEdgeCount);
            node.put("unique_note_time_count", uniqueNoteTimes.size());
            if (meta != null) {
                node.set("post_random_meta", meta);
            }
            return node;
        }
    }

    private static final class KeylogSummary {
        int count;
        int keyDownCount;
        int keyUpCount;
        long firstTimeUs;
        long lastTimeUs;
        boolean ordered;
        boolean reconstructed;
        final TreeSet<Long> uniqueTimes = new TreeSet<>();

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("count", count);
            node.put("key_down_count", keyDownCount);
            node.put("key_up_count", keyUpCount);
            node.put("first_time_us", firstTimeUs);
            node.put("last_time_us", lastTimeUs);
            node.put("ordered", ordered);
            node.put("native_keyinputlog_reconstructed", reconstructed);
            node.put("unique_keylog_time_count", uniqueTimes.size());
            return node;
        }
    }

    private static final class BmsSummary {
        String sha256 = "";
        String title = "";
        String path = "";
        String decodedTitle = "";
        String decodedPath = "";
        String canonicalTitle = "";
        String canonicalSubtitle = "";
        String canonicalGenre = "";
        String canonicalArtist = "";
        String canonicalPath = "";
        String metadataSource = "";
        String metadataError = "";
        boolean textEncodingGuardApplied;
        String mode = "";
        int judgeRank = -1;
        int rawJudgeRank = -1;
        double total = -1.0d;
        int totalNotes = -1;
        int lnmode = -1;
        int timelineCount = -1;
        long lastNoteTimeUs = -1L;
        long marginTimeUs = -1L;
        boolean normalizedByPlayerresourcePipeline;

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("sha256", sha256);
            node.put("title", title);
            node.put("path", path);
            node.put("decoded_title", decodedTitle);
            node.put("decoded_path", decodedPath);
            node.put("canonical_title", canonicalTitle);
            node.put("canonical_subtitle", canonicalSubtitle);
            node.put("canonical_genre", canonicalGenre);
            node.put("canonical_artist", canonicalArtist);
            node.put("canonical_path", canonicalPath);
            node.put("metadata_source", metadataSource);
            node.put("metadata_error", metadataError);
            node.put("text_encoding_guard_applied", textEncodingGuardApplied);
            node.put("mode", mode);
            node.put("judge_rank", judgeRank);
            node.put("raw_judge_rank", rawJudgeRank);
            node.put("total", total);
            node.put("total_notes", totalNotes);
            node.put("lnmode", lnmode);
            node.put("timeline_count", timelineCount);
            node.put("last_note_time_us", lastNoteTimeUs);
            node.put("margin_time_us", marginTimeUs);
            node.put("normalized_by_playerresource_pipeline", normalizedByPlayerresourcePipeline);
            return node;
        }
    }

    private static final class DriveSummary {
        boolean ran;
        String tickSource = "";
        long driverTickUs;
        boolean useCapturedTicks;
        boolean eventUpdatesEnabled;
        int capturedTickCount;
        long elapsedMs;
        int keylogCount;
        int replayEventsApplied;
        int replayEventsAfterCaptureEnd;
        int keyDownEventsApplied;
        int keyUpEventsApplied;
        int invalidKeyEvents;
        int judgeUpdateCount;
        int tickUpdateCount;
        int eventUpdateCount;
        long startTimeUs;
        long endTimeUs;
        long maxUpdateGapUs;
        int modelTotalNotes;
        int pastNotes;
        boolean noteEnd;
        int scoreNotes;
        int passnotes;
        int exscore;
        int maxcombo;
        int scoreMinbp;
        int computedMinbp;
        int unjudgedNotes;
        int scoreClear;
        int scoreGauge;
        int computedScoreGauge = -1;
        boolean gaugePresent;
        int gaugeType = -1;
        int gaugeTypeBeforeAutoShift = -1;
        int gaugeTypeLength = -1;
        float gaugeValue = -1.0f;
        int gaugeValueBits;
        boolean selectedGaugeQualified;
        int gaugeAutoShift;
        int bottomShiftableGauge;
        boolean gaugeAutoShiftApplied;
        boolean playerConfigLoaded;
        String systemConfigSource = "";
        String playerConfigSource = "";
        String playerConfigValueSource = "";
        boolean playerConfigSnapshotPresent;
        int playerConfigSnapshotAppliedFields;
        int playerConfigSnapshotErrorCount;
        String playerConfigSnapshotFirstError = "";
        int clearId = -1;
        String clearName = "";
        float[] gaugeValues = new float[0];
        int[] gaugeValueBitsByType = new int[0];
        int[] gaugeClearIds = new int[0];
        String[] gaugeClearNames = new String[0];
        int totalJudgeEvents;
        int judgePg;
        int judgeGr;
        int judgeGd;
        int judgeBd;
        int judgePr;
        int judgeMs;
        int judgePgEarly;
        int judgePgLate;
        int judgeGrEarly;
        int judgeGrLate;
        int judgeGdEarly;
        int judgeGdLate;
        int judgeBdEarly;
        int judgeBdLate;
        int judgePrEarly;
        int judgePrLate;
        int judgeMsEarly;
        int judgeMsLate;
        boolean traceJudgeDeltas;
        int traceDeltaLimit;
        int traceDeltaDropped;
        JudgeSnapshot traceInitialSnapshot;
        JudgeSnapshot tracePreviousSnapshot;
        JudgeSnapshot traceFinalSnapshot;
        final ArrayList<JudgeDelta> judgeDeltaTrace = new ArrayList<>();
        final ArrayList<ReplayInputTraceEvent> replayInputTrace = new ArrayList<>();

        ObjectNode coreJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("notes", scoreNotes);
            node.put("passnotes", passnotes);
            node.put("exscore", exscore);
            node.put("maxcombo", maxcombo);
            node.put("minbp", computedMinbp);
            node.put("clear", clearId);
            node.put("clear_name", clearName);
            node.put("gauge", computedScoreGauge);
            node.put("selected_gauge_type", gaugeType);
            node.put("gauge_value", gaugeValue);
            node.put("gauge_value_bits", gaugeValueBits);
            node.set("judge_counts", judgeCountsJson());
            return node;
        }

        ObjectNode toJson() {
            ObjectNode node = coreJson();
            node.put("ran", ran);
            node.put("tick_source", tickSource);
            node.put("driver_tick_us", driverTickUs);
            node.put("use_captured_ticks", useCapturedTicks);
            node.put("event_updates_enabled", eventUpdatesEnabled);
            node.put("captured_tick_count", capturedTickCount);
            node.put("elapsed_ms", elapsedMs);
            node.put("keylog_count", keylogCount);
            node.put("replay_events_applied", replayEventsApplied);
            node.put("replay_events_after_capture_end", replayEventsAfterCaptureEnd);
            node.put("key_down_events_applied", keyDownEventsApplied);
            node.put("key_up_events_applied", keyUpEventsApplied);
            node.put("invalid_key_events", invalidKeyEvents);
            node.put("judge_update_count", judgeUpdateCount);
            node.put("tick_update_count", tickUpdateCount);
            node.put("event_update_count", eventUpdateCount);
            node.put("start_time_us", startTimeUs);
            node.put("end_time_us", endTimeUs);
            node.put("max_update_gap_us", maxUpdateGapUs);
            node.put("model_total_notes", modelTotalNotes);
            node.put("past_notes", pastNotes);
            node.put("note_end", noteEnd);
            node.put("score_minbp_field", scoreMinbp);
            node.put("computed_minbp", computedMinbp);
            node.put("unjudged_notes", unjudgedNotes);
            node.put("score_clear_field", scoreClear);
            node.put("score_gauge_field", scoreGauge);
            node.put("computed_score_gauge", computedScoreGauge);
            node.put("total_judge_events", totalJudgeEvents);
            node.put("gauge_present", gaugePresent);
            node.put("selected_gauge_type", gaugeType);
            node.put("selected_gauge_before_auto_shift", gaugeTypeBeforeAutoShift);
            node.put("selected_gauge_qualified", selectedGaugeQualified);
            node.put("gauge_auto_shift", gaugeAutoShift);
            node.put("bottom_shiftable_gauge", bottomShiftableGauge);
            node.put("gauge_auto_shift_applied", gaugeAutoShiftApplied);
            node.put("player_config_loaded", playerConfigLoaded);
            node.put("system_config_source", systemConfigSource);
            node.put("player_config_source", playerConfigSource);
            node.put("player_config_value_source", playerConfigValueSource);
            node.put("player_config_snapshot_present", playerConfigSnapshotPresent);
            node.put("player_config_snapshot_applied_fields", playerConfigSnapshotAppliedFields);
            node.put("player_config_snapshot_error_count", playerConfigSnapshotErrorCount);
            node.put("player_config_snapshot_first_error", playerConfigSnapshotFirstError);
            node.put("gauge_type_length", gaugeTypeLength);
            node.put("gauge_values_bits_csv", gaugeValueBitsCsv());
            ArrayNode gauges = node.putArray("gauge_values");
            for (int i = 0; i < gaugeValues.length; i++) {
                ObjectNode gauge = gauges.addObject();
                gauge.put("type", i);
                gauge.put("value", gaugeValues[i]);
                gauge.put("value_bits", i < gaugeValueBitsByType.length ? gaugeValueBitsByType[i] : 0);
                gauge.put("clear_id", i < gaugeClearIds.length ? gaugeClearIds[i] : -1);
                gauge.put("clear_name", i < gaugeClearNames.length ? gaugeClearNames[i] : "");
            }
            node.set("judge_delta_trace", judgeDeltaTraceJson());
            node.set("replay_input_trace", replayInputTraceJson());
            node.put("media_loaded", false);
            node.put("gui_created", false);
            return node;
        }

        String gaugeValueBitsCsv() {
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < gaugeValueBitsByType.length; i++) {
                if (i > 0) {
                    builder.append(',');
                }
                builder.append(gaugeValueBitsByType[i]);
            }
            return builder.toString();
        }

        private ObjectNode judgeCountsJson() {
            ObjectNode counts = JSON.createObjectNode();
            putJudgeCount(counts, "pg", judgePg, judgePgEarly, judgePgLate);
            putJudgeCount(counts, "gr", judgeGr, judgeGrEarly, judgeGrLate);
            putJudgeCount(counts, "gd", judgeGd, judgeGdEarly, judgeGdLate);
            putJudgeCount(counts, "bd", judgeBd, judgeBdEarly, judgeBdLate);
            putJudgeCount(counts, "pr", judgePr, judgePrEarly, judgePrLate);
            putJudgeCount(counts, "ms", judgeMs, judgeMsEarly, judgeMsLate);
            return counts;
        }

        private ObjectNode judgeDeltaTraceJson() {
            ObjectNode trace = JSON.createObjectNode();
            trace.put("enabled", traceJudgeDeltas);
            trace.put("limit", traceDeltaLimit);
            trace.put("recorded_count", judgeDeltaTrace.size());
            trace.put("dropped_count", traceDeltaDropped);
            if (traceInitialSnapshot != null) {
                trace.set("initial", traceInitialSnapshot.toJson());
            }
            if (traceFinalSnapshot != null) {
                trace.set("final", traceFinalSnapshot.toJson());
            }
            ArrayNode events = trace.putArray("events");
            if (traceJudgeDeltas) {
                for (JudgeDelta delta : judgeDeltaTrace) {
                    events.add(delta.toJson());
                }
            }
            return trace;
        }

        private ObjectNode replayInputTraceJson() {
            ObjectNode trace = JSON.createObjectNode();
            trace.put("enabled", traceJudgeDeltas);
            trace.put("recorded_count", replayInputTrace.size());
            ArrayNode events = trace.putArray("events");
            if (traceJudgeDeltas) {
                for (ReplayInputTraceEvent event : replayInputTrace) {
                    events.add(event.toJson());
                }
            }
            return trace;
        }

        private void putJudgeCount(ObjectNode counts, String name, int total, int early, int late) {
            ObjectNode item = counts.putObject(name);
            item.put("total", total);
            item.put("early", early);
            item.put("late", late);
        }
    }

    private static final class ReplayInputTraceEvent {
        final int index;
        final long timeUs;
        final int keycode;
        final boolean pressed;

        ReplayInputTraceEvent(int index, long timeUs, int keycode, boolean pressed) {
            this.index = index;
            this.timeUs = timeUs;
            this.keycode = keycode;
            this.pressed = pressed;
        }

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("index", index);
            node.put("time_us", timeUs);
            node.put("keycode", keycode);
            node.put("pressed", pressed);
            return node;
        }
    }

    private static final class JudgeSnapshot {
        long tickUs;
        int pg;
        int gr;
        int gd;
        int bd;
        int pr;
        int ms;
        int passnotes;
        int exscore;
        int combo;
        int minbp;
        int scoreClear;
        int scoreGauge;
        boolean noteEnd;
        int pastNotes;
        int selectedGaugeType = -1;
        int gaugeValueBits;
        boolean selectedGaugeQualified;
        String gaugeValuesBitsCsv = "";

        static JudgeSnapshot capture(long tickUs, JudgeManager judge, BMSPlayer player) {
            JudgeSnapshot snapshot = new JudgeSnapshot();
            snapshot.tickUs = tickUs;
            ScoreData score = judge.getScoreData();
            if (score != null) {
                snapshot.pg = score.getJudgeCount(0);
                snapshot.gr = score.getJudgeCount(1);
                snapshot.gd = score.getJudgeCount(2);
                snapshot.bd = score.getJudgeCount(3);
                snapshot.pr = score.getJudgeCount(4);
                snapshot.ms = score.getJudgeCount(5);
                snapshot.passnotes = score.getPassnotes();
                snapshot.exscore = score.getExscore();
                snapshot.combo = score.getCombo();
                snapshot.minbp = score.getMinbp();
                snapshot.scoreClear = score.getClear();
                snapshot.scoreGauge = score.getGauge();
            }
            snapshot.noteEnd = player.isNoteEnd();
            snapshot.pastNotes = player.getPastNotes();
            GrooveGauge gauge = player.getGauge();
            if (gauge != null) {
                snapshot.selectedGaugeType = gauge.getType();
                snapshot.gaugeValueBits = Float.floatToIntBits(gauge.getValue());
                snapshot.selectedGaugeQualified = gauge.isQualified();
                snapshot.gaugeValuesBitsCsv = gaugeValuesBitsCsv(gauge);
            }
            return snapshot;
        }

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("tick_us", tickUs);
            node.put("pg", pg);
            node.put("gr", gr);
            node.put("gd", gd);
            node.put("bd", bd);
            node.put("pr", pr);
            node.put("ms", ms);
            node.put("passnotes", passnotes);
            node.put("exscore", exscore);
            node.put("combo", combo);
            node.put("minbp_field", minbp);
            node.put("score_clear_field", scoreClear);
            node.put("score_gauge_field", scoreGauge);
            node.put("note_end", noteEnd);
            node.put("past_notes", pastNotes);
            node.put("selected_gauge_type", selectedGaugeType);
            node.put("gauge_value_bits", gaugeValueBits);
            node.put("selected_gauge_qualified", selectedGaugeQualified);
            node.put("gauge_values_bits_csv", gaugeValuesBitsCsv);
            return node;
        }

        private static String gaugeValuesBitsCsv(GrooveGauge gauge) {
            StringBuilder builder = new StringBuilder();
            int length = gauge.getGaugeTypeLength();
            for (int i = 0; i < length; i++) {
                if (i > 0) {
                    builder.append(',');
                }
                builder.append(Float.floatToIntBits(gauge.getValue(i)));
            }
            return builder.toString();
        }
    }

    private static final class JudgeDelta {
        int sequence;
        long previousTickUs;
        long tickUs;
        int deltaPg;
        int deltaGr;
        int deltaGd;
        int deltaBd;
        int deltaPr;
        int deltaMs;
        int deltaPassnotes;
        int deltaExscore;
        int deltaCombo;
        int deltaMinbp;
        boolean noteEndChanged;
        boolean pastNotesChanged;
        boolean selectedGaugeTypeChanged;
        boolean gaugeValueChanged;
        boolean gaugeValuesChanged;
        JudgeSnapshot after;

        static JudgeDelta between(int sequence, JudgeSnapshot before, JudgeSnapshot after) {
            JudgeDelta delta = new JudgeDelta();
            delta.sequence = sequence;
            delta.previousTickUs = before.tickUs;
            delta.tickUs = after.tickUs;
            delta.deltaPg = after.pg - before.pg;
            delta.deltaGr = after.gr - before.gr;
            delta.deltaGd = after.gd - before.gd;
            delta.deltaBd = after.bd - before.bd;
            delta.deltaPr = after.pr - before.pr;
            delta.deltaMs = after.ms - before.ms;
            delta.deltaPassnotes = after.passnotes - before.passnotes;
            delta.deltaExscore = after.exscore - before.exscore;
            delta.deltaCombo = after.combo - before.combo;
            delta.deltaMinbp = after.minbp - before.minbp;
            delta.noteEndChanged = after.noteEnd != before.noteEnd;
            delta.pastNotesChanged = after.pastNotes != before.pastNotes;
            delta.selectedGaugeTypeChanged = after.selectedGaugeType != before.selectedGaugeType;
            delta.gaugeValueChanged = after.gaugeValueBits != before.gaugeValueBits;
            delta.gaugeValuesChanged = !after.gaugeValuesBitsCsv.equals(before.gaugeValuesBitsCsv);
            delta.after = after;
            return delta;
        }

        boolean changed() {
            return deltaPg != 0 || deltaGr != 0 || deltaGd != 0
                    || deltaBd != 0 || deltaPr != 0 || deltaMs != 0
                    || deltaPassnotes != 0 || deltaExscore != 0 || deltaCombo != 0 || deltaMinbp != 0
                    || noteEndChanged || pastNotesChanged
                    || selectedGaugeTypeChanged || gaugeValueChanged || gaugeValuesChanged;
        }

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("sequence", sequence);
            node.put("previous_tick_us", previousTickUs);
            node.put("tick_us", tickUs);
            node.put("delta_pg", deltaPg);
            node.put("delta_gr", deltaGr);
            node.put("delta_gd", deltaGd);
            node.put("delta_bd", deltaBd);
            node.put("delta_pr", deltaPr);
            node.put("delta_ms", deltaMs);
            node.put("delta_passnotes", deltaPassnotes);
            node.put("delta_exscore", deltaExscore);
            node.put("delta_combo", deltaCombo);
            node.put("delta_minbp_field", deltaMinbp);
            node.put("note_end_changed", noteEndChanged);
            node.put("past_notes_changed", pastNotesChanged);
            node.put("selected_gauge_type_changed", selectedGaugeTypeChanged);
            node.put("gauge_value_changed", gaugeValueChanged);
            node.put("gauge_values_changed", gaugeValuesChanged);
            node.set("after", after.toJson());
            return node;
        }
    }

    private static final class CloneRuleProfile {
        static final String GAUGE_PRESET_RAW_DELTA = "raw_delta";
        static final String GAUGE_PRESET_LR2_TOTAL_NORMAL_HARD30_EXHARD2X = "lr2_total_normal_hard30_exhard2x";
        String id = "official_beatoraja_clone";
        String displayName = "beatoraja official clone";
        String baseClone = "oraja";
        String profileKind = "official_preset";
        String cloneScoreStrength = "official_rule_clone";
        boolean referenceOnly = false;
        boolean officialRuleClone = true;
        boolean customJudgeEnabled = false;
        boolean customGaugeEnabled = false;
        String msPreset = "oraja";
        String gaugePreset = GAUGE_PRESET_RAW_DELTA;
        double pgSlowWindowMs = 20.0d;
        double pgFastWindowMs = 20.0d;
        double grSlowWindowMs = 60.0d;
        double grFastWindowMs = 60.0d;
        double gdSlowWindowMs = 150.0d;
        double gdFastWindowMs = 150.0d;
        double bdSlowWindowMs = 280.0d;
        double bdFastWindowMs = 220.0d;
        double prSlowWindowMs = 500.0d;
        double prFastWindowMs = 500.0d;
        double msSlowWindowMs = 150.0d;
        double msFastWindowMs = 500.0d;
        String sourceFile = "";
        String loadStatus = "default";
        String loadError = "";
        final ArrayList<GaugeOverride> gaugeOverrides = new ArrayList<>();

        static CloneRuleProfile load(Path profileFile, String requestedId, String forceRuleSet, Path targetJar) {
            CloneRuleProfile fallback = defaultProfile(forceRuleSet, targetJar);
            fallback.sourceFile = profileFile == null ? "" : profileFile.toString();
            if (profileFile == null || !Files.exists(profileFile)) {
                fallback.loadStatus = "default_profile_file_missing";
                return fallback;
            }
            try {
                JsonNode root = JSON.readTree(profileFile.toFile());
                String activeId = requestedId == null || requestedId.isEmpty()
                        ? text(root, "activeProfileId")
                        : requestedId;
                if (activeId.isEmpty()) activeId = fallback.id;
                JsonNode profiles = root.get("profiles");
                if (profiles == null || !profiles.isArray()) {
                    fallback.loadStatus = "default_profiles_array_missing";
                    return fallback;
                }
                for (JsonNode profileNode : profiles) {
                    if (activeId.equals(text(profileNode, "id"))) {
                        CloneRuleProfile profile = fromJson(profileNode, fallback);
                        profile.sourceFile = profileFile.toString();
                        profile.loadStatus = "loaded";
                        return profile;
                    }
                }
                fallback.loadStatus = "default_profile_id_not_found";
                fallback.loadError = "profile not found: " + activeId;
            } catch (Throwable t) {
                fallback.loadStatus = "default_profile_load_failed";
                fallback.loadError = t.getClass().getName() + ": " + nullToEmpty(t.getMessage());
            }
            return fallback;
        }

        private static CloneRuleProfile defaultProfile(String forceRuleSet, Path targetJar) {
            CloneRuleProfile profile = new CloneRuleProfile();
            String jarName = targetJar == null || targetJar.getFileName() == null
                    ? ""
                    : targetJar.getFileName().toString().toLowerCase(Locale.ROOT);
            if ("lr2oraja".equalsIgnoreCase(forceRuleSet) || jarName.contains("lr2")) {
                profile.id = "official_lr2oraja_clone";
                profile.displayName = "LR2oraja official clone";
                profile.baseClone = "lr2oraja";
                profile.pgSlowWindowMs = 21.0d;
                profile.pgFastWindowMs = 21.0d;
                profile.grSlowWindowMs = 60.0d;
                profile.grFastWindowMs = 60.0d;
                profile.gdSlowWindowMs = 120.0d;
                profile.gdFastWindowMs = 120.0d;
                profile.bdSlowWindowMs = 200.0d;
                profile.bdFastWindowMs = 200.0d;
                profile.prSlowWindowMs = 500.0d;
                profile.prFastWindowMs = 500.0d;
                profile.msSlowWindowMs = 0.0d;
                profile.msFastWindowMs = 1000.0d;
                profile.msPreset = "lr2";
            }
            return profile;
        }

        private static CloneRuleProfile fromJson(JsonNode node, CloneRuleProfile fallback) {
            CloneRuleProfile profile = new CloneRuleProfile();
            profile.id = textOr(node, "id", fallback.id);
            profile.displayName = textOr(node, "displayName", profile.id);
            profile.baseClone = textOr(node, "baseClone", fallback.baseClone);
            profile.profileKind = textOr(node, "profileKind", fallback.profileKind);
            if ("lr2oraja".equalsIgnoreCase(profile.baseClone)) {
                profile.pgSlowWindowMs = 21.0d;
                profile.pgFastWindowMs = 21.0d;
                profile.grSlowWindowMs = 60.0d;
                profile.grFastWindowMs = 60.0d;
                profile.gdSlowWindowMs = 120.0d;
                profile.gdFastWindowMs = 120.0d;
                profile.bdSlowWindowMs = 200.0d;
                profile.bdFastWindowMs = 200.0d;
                profile.prSlowWindowMs = 500.0d;
                profile.prFastWindowMs = 500.0d;
                profile.msSlowWindowMs = 0.0d;
                profile.msFastWindowMs = 1000.0d;
                profile.msPreset = "lr2";
            } else {
                profile.pgSlowWindowMs = 20.0d;
                profile.pgFastWindowMs = 20.0d;
                profile.grSlowWindowMs = 60.0d;
                profile.grFastWindowMs = 60.0d;
                profile.gdSlowWindowMs = 150.0d;
                profile.gdFastWindowMs = 150.0d;
                profile.bdSlowWindowMs = 280.0d;
                profile.bdFastWindowMs = 220.0d;
                profile.prSlowWindowMs = 500.0d;
                profile.prFastWindowMs = 500.0d;
                profile.msSlowWindowMs = 150.0d;
                profile.msFastWindowMs = 500.0d;
                profile.msPreset = "oraja";
            }
            JsonNode treatment = node.get("irTreatment");
            profile.cloneScoreStrength = textOr(treatment, "cloneScoreStrength",
                    "user_defined_reference".equalsIgnoreCase(profile.profileKind)
                            ? "user_defined_reference"
                            : "official_rule_clone");
            profile.referenceOnly = boolValue(treatment, "referenceOnly",
                    "user_defined_reference".equalsIgnoreCase(profile.profileKind));
            profile.officialRuleClone = boolValue(treatment, "officialRuleClone", !profile.referenceOnly);

            JsonNode judge = node.get("customJudge");
            profile.customJudgeEnabled = boolValue(judge, "enabled", false);
            profile.msPreset = normalizeMsPreset(textOr(judge, "msPreset", profile.msPreset), profile.msPreset);
            JsonNode windows = judge == null ? null : judge.get("windowsMs");
            profile.pgSlowWindowMs = judgeWindowMs(windows, "pg", "Slow", profile.pgSlowWindowMs);
            profile.pgFastWindowMs = judgeWindowMs(windows, "pg", "Fast", profile.pgFastWindowMs);
            profile.grSlowWindowMs = judgeWindowMs(windows, "gr", "Slow", profile.grSlowWindowMs);
            profile.grFastWindowMs = judgeWindowMs(windows, "gr", "Fast", profile.grFastWindowMs);
            profile.gdSlowWindowMs = judgeWindowMs(windows, "gd", "Slow", profile.gdSlowWindowMs);
            profile.gdFastWindowMs = judgeWindowMs(windows, "gd", "Fast", profile.gdFastWindowMs);
            profile.bdSlowWindowMs = judgeWindowMs(windows, "bd", "Slow", profile.bdSlowWindowMs);
            profile.bdFastWindowMs = judgeWindowMs(windows, "bd", "Fast", profile.bdFastWindowMs);
            profile.prSlowWindowMs = judgeWindowMs(windows, "pr", "Slow", profile.prSlowWindowMs);
            profile.prFastWindowMs = judgeWindowMs(windows, "pr", "Fast", profile.prFastWindowMs);
            profile.msSlowWindowMs = judgeWindowMs(windows, "ms", "Slow", profile.msSlowWindowMs);
            profile.msFastWindowMs = judgeWindowMs(windows, "ms", "Fast", profile.msFastWindowMs);
            applyMsPreset(profile);

            JsonNode gauge = node.get("customGauge");
            profile.customGaugeEnabled = boolValue(gauge, "enabled", false);
            profile.gaugePreset = normalizeGaugePreset(textOr(gauge, "preset", profile.gaugePreset));
            JsonNode gauges = gauge == null ? null : gauge.get("gauges");
            profile.gaugeOverrides.add(gaugeOverride(gauges, "assist_easy", 0));
            profile.gaugeOverrides.add(gaugeOverride(gauges, "easy", 1));
            profile.gaugeOverrides.add(gaugeOverride(gauges, "normal", 2));
            profile.gaugeOverrides.add(gaugeOverride(gauges, "hard", 3));
            profile.gaugeOverrides.add(gaugeOverride(gauges, "exhard", 4));
            return profile;
        }

        private static String normalizeMsPreset(String value, String fallback) {
            String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
            if ("lr2oraja".equals(normalized)) normalized = "lr2";
            if ("beatoraja".equals(normalized)) normalized = "oraja";
            if ("lr2".equals(normalized) || "oraja".equals(normalized)) {
                return normalized;
            }
            return fallback == null || fallback.isEmpty() ? "oraja" : fallback;
        }

        private static void applyMsPreset(CloneRuleProfile profile) {
            if ("lr2".equalsIgnoreCase(profile.msPreset)) {
                profile.msSlowWindowMs = 0.0d;
                profile.msFastWindowMs = 1000.0d;
            } else {
                profile.msSlowWindowMs = 150.0d;
                profile.msFastWindowMs = 500.0d;
                profile.msPreset = "oraja";
            }
        }

        private static String normalizeGaugePreset(String value) {
            String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
            if (normalized.isEmpty()) {
                return GAUGE_PRESET_RAW_DELTA;
            }
            if ("lr2".equals(normalized) || "lr2_custom".equals(normalized)
                    || "lr2_total".equals(normalized)) {
                return GAUGE_PRESET_LR2_TOTAL_NORMAL_HARD30_EXHARD2X;
            }
            if (GAUGE_PRESET_LR2_TOTAL_NORMAL_HARD30_EXHARD2X.equals(normalized)
                    || GAUGE_PRESET_RAW_DELTA.equals(normalized)) {
                return normalized;
            }
            return GAUGE_PRESET_RAW_DELTA;
        }

        private static double judgeWindowMs(JsonNode windows, String judge, String side, double fallback) {
            String key = judge + side;
            double legacy = doubleValue(windows, judge, Double.NaN);
            return doubleValue(windows, key, Double.isNaN(legacy) ? fallback : legacy);
        }

        private static GaugeOverride gaugeOverride(JsonNode gauges, String name, int type) {
            JsonNode node = gauges == null ? null : gauges.get(name);
            GaugeOverride gauge = new GaugeOverride();
            gauge.name = name;
            gauge.type = type;
            gauge.initial = (float) doubleValue(node, "initial", type >= 3 ? 100.0d : 20.0d);
            gauge.clearThreshold = (float) doubleValue(node, "clearThreshold", type >= 3 ? 1.0d : 80.0d);
            JsonNode delta = node == null ? null : node.get("delta");
            gauge.delta[0] = (float) doubleValue(delta, "pg", 0.16d);
            gauge.delta[1] = (float) doubleValue(delta, "gr", 0.16d);
            gauge.delta[2] = (float) doubleValue(delta, "gd", 0.0d);
            gauge.delta[3] = (float) doubleValue(delta, "bd", -4.0d);
            gauge.delta[4] = (float) doubleValue(delta, "pr", -6.0d);
            gauge.delta[5] = (float) doubleValue(delta, "ms", -6.0d);
            return gauge;
        }

        String validateJudgeWindows() {
            if (!isFiniteNonNegative(pgSlowWindowMs) || !isFiniteNonNegative(pgFastWindowMs)
                    || !isFiniteNonNegative(grSlowWindowMs) || !isFiniteNonNegative(grFastWindowMs)
                    || !isFiniteNonNegative(gdSlowWindowMs) || !isFiniteNonNegative(gdFastWindowMs)
                    || !isFiniteNonNegative(bdSlowWindowMs) || !isFiniteNonNegative(bdFastWindowMs)
                    || !isFiniteNonNegative(prSlowWindowMs) || !isFiniteNonNegative(prFastWindowMs)
                    || !isFiniteNonNegative(msSlowWindowMs) || !isFiniteNonNegative(msFastWindowMs)) {
                return "custom judge windows must be finite non-negative numbers";
            }
            if (!(pgSlowWindowMs < grSlowWindowMs && grSlowWindowMs < gdSlowWindowMs
                    && gdSlowWindowMs < bdSlowWindowMs && bdSlowWindowMs < prSlowWindowMs
                    && pgFastWindowMs < grFastWindowMs && grFastWindowMs < gdFastWindowMs
                    && gdFastWindowMs < bdFastWindowMs && bdFastWindowMs < prFastWindowMs)) {
                return "custom judge windows must satisfy PG < GR < GD < BD < PR on both SLOW and FAST sides; MS is allowed to overlap";
            }
            return "";
        }

        long[][] noteJudgeTableUs() {
            return new long[][] {
                    judgeRowUs(pgSlowWindowMs, pgFastWindowMs),
                    judgeRowUs(grSlowWindowMs, grFastWindowMs),
                    judgeRowUs(gdSlowWindowMs, gdFastWindowMs),
                    judgeRowUs(bdSlowWindowMs, bdFastWindowMs),
                    judgeRowUs(msSlowWindowMs, msFastWindowMs)
            };
        }

        long[] judgeRowUs(double slowMs, double fastMs) {
            return new long[] {
                    -Math.max(0L, Math.round(slowMs * 1000.0d)),
                    Math.max(0L, Math.round(fastMs * 1000.0d))
            };
        }

        ObjectNode judgeWindowsToJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("pgSlow", pgSlowWindowMs);
            node.put("pgFast", pgFastWindowMs);
            node.put("grSlow", grSlowWindowMs);
            node.put("grFast", grFastWindowMs);
            node.put("gdSlow", gdSlowWindowMs);
            node.put("gdFast", gdFastWindowMs);
            node.put("bdSlow", bdSlowWindowMs);
            node.put("bdFast", bdFastWindowMs);
            node.put("prSlow", prSlowWindowMs);
            node.put("prFast", prFastWindowMs);
            node.put("msSlow", msSlowWindowMs);
            node.put("msFast", msFastWindowMs);
            return node;
        }

        ArrayNode gaugeOverridesToJson() {
            ArrayNode array = JSON.createArrayNode();
            for (GaugeOverride gauge : gaugeOverrides) {
                array.add(gauge.toJson());
            }
            return array;
        }

        GaugeOverride gaugeOverrideByType(int type) {
            for (GaugeOverride gauge : gaugeOverrides) {
                if (gauge != null && gauge.type == type) {
                    return gauge;
                }
            }
            return null;
        }

        GaugeOverride effectiveGaugeOverride(GaugeOverride source, BMSModel model, GaugeOverride hardBase) {
            GaugeOverride effective = source.copy();
            if (!GAUGE_PRESET_LR2_TOTAL_NORMAL_HARD30_EXHARD2X.equals(gaugePreset)) {
                effective.effectiveRule = GAUGE_PRESET_RAW_DELTA;
                return effective;
            }

            effective.effectiveRule = GAUGE_PRESET_LR2_TOTAL_NORMAL_HARD30_EXHARD2X;
            effective.setMinMax = true;
            effective.min = effective.type <= 2 ? 2.0f : 0.0f;
            effective.max = 100.0f;
            effective.setDeath = effective.type >= 3;
            effective.death = 2.0f;

            if (effective.type <= 2) {
                float totalFactor = chartTotalFactor(model);
                effective.chartTotalFactor = totalFactor;
                effective.totalAppliedToPositive = true;
                for (int i = 0; i < 3 && i < effective.delta.length; i++) {
                    if (effective.delta[i] > 0.0f) {
                        effective.delta[i] *= totalFactor;
                    }
                }
                effective.setGuts = true;
                effective.guts = new float[0][];
            } else if (effective.type == 3) {
                effective.setGuts = true;
                effective.guts = new float[][]{{30.0f, 0.5f}};
            } else if (effective.type == 4) {
                GaugeOverride hard = hardBase == null ? source : hardBase;
                for (int i = 0; i < effective.delta.length; i++) {
                    float value = hard.delta[i];
                    effective.delta[i] = value < 0.0f ? value * 2.0f : value;
                }
                effective.setGuts = true;
                effective.guts = new float[0][];
                effective.exhardDerivedFromHard = true;
            }
            return effective;
        }

        private static float chartTotalFactor(BMSModel model) {
            if (model == null || model.getTotalNotes() <= 0) {
                return 1.0f;
            }
            double total = model.getTotal();
            if (Double.isNaN(total) || Double.isInfinite(total)) {
                return 1.0f;
            }
            return (float) (total / model.getTotalNotes());
        }

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("id", id);
            node.put("display_name", displayName);
            node.put("base_clone", baseClone);
            node.put("profile_kind", profileKind);
            node.put("clone_score_strength", cloneScoreStrength);
            node.put("reference_only", referenceOnly);
            node.put("official_rule_clone", officialRuleClone);
            node.put("custom_judge_enabled", customJudgeEnabled);
            node.put("custom_gauge_enabled", customGaugeEnabled);
            node.put("ms_preset", msPreset);
            node.put("gauge_preset", gaugePreset);
            node.put("source_file", sourceFile);
            node.put("load_status", loadStatus);
            node.put("load_error", loadError);
            node.set("judge_windows_ms", judgeWindowsToJson());
            node.set("gauge_overrides", gaugeOverridesToJson());
            ObjectNode treatment = node.putObject("ir_treatment");
            treatment.put("clone_score_strength", cloneScoreStrength);
            treatment.put("reference_only", referenceOnly);
            treatment.put("official_rule_clone", officialRuleClone);
            treatment.put("actual_play_result", false);
            treatment.put("clone_player_result", true);
            return node;
        }

        private static boolean isFiniteNonNegative(double value) {
            return !Double.isNaN(value) && !Double.isInfinite(value) && value >= 0.0d;
        }
    }

    private static final class GaugeOverride {
        String name = "";
        int type = -1;
        float initial;
        float clearThreshold;
        final float[] delta = new float[6];
        String effectiveRule = CloneRuleProfile.GAUGE_PRESET_RAW_DELTA;
        boolean setMinMax;
        float min;
        float max;
        boolean setDeath;
        float death;
        boolean setGuts;
        float[][] guts;
        boolean totalAppliedToPositive;
        float chartTotalFactor = 1.0f;
        boolean exhardDerivedFromHard;

        GaugeOverride copy() {
            GaugeOverride copy = new GaugeOverride();
            copy.name = name;
            copy.type = type;
            copy.initial = initial;
            copy.clearThreshold = clearThreshold;
            System.arraycopy(delta, 0, copy.delta, 0, delta.length);
            copy.effectiveRule = effectiveRule;
            copy.setMinMax = setMinMax;
            copy.min = min;
            copy.max = max;
            copy.setDeath = setDeath;
            copy.death = death;
            copy.setGuts = setGuts;
            copy.guts = cloneGuts(guts);
            copy.totalAppliedToPositive = totalAppliedToPositive;
            copy.chartTotalFactor = chartTotalFactor;
            copy.exhardDerivedFromHard = exhardDerivedFromHard;
            return copy;
        }

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("name", name);
            node.put("type", type);
            node.put("initial", initial);
            node.put("clear_threshold", clearThreshold);
            ObjectNode deltaNode = node.putObject("delta");
            deltaNode.put("pg", delta[0]);
            deltaNode.put("gr", delta[1]);
            deltaNode.put("gd", delta[2]);
            deltaNode.put("bd", delta[3]);
            deltaNode.put("pr", delta[4]);
            deltaNode.put("ms", delta[5]);
            node.put("effective_rule", effectiveRule);
            node.put("total_applied_to_positive", totalAppliedToPositive);
            node.put("chart_total_factor", chartTotalFactor);
            node.put("exhard_derived_from_hard", exhardDerivedFromHard);
            if (setMinMax) {
                node.put("min", min);
                node.put("max", max);
            }
            if (setDeath) {
                node.put("death", death);
            }
            if (setGuts) {
                ArrayNode gutsNode = node.putArray("guts");
                if (guts != null) {
                    for (float[] gut : guts) {
                        ArrayNode row = gutsNode.addArray();
                        row.add(gut.length > 0 ? gut[0] : 0.0f);
                        row.add(gut.length > 1 ? gut[1] : 1.0f);
                    }
                }
            }
            return node;
        }

        private static float[][] cloneGuts(float[][] source) {
            if (source == null) {
                return null;
            }
            float[][] clone = new float[source.length][];
            for (int i = 0; i < source.length; i++) {
                clone[i] = source[i] == null ? new float[0] : source[i].clone();
            }
            return clone;
        }
    }

    private static final class PlayerRuntimeConfig {
        boolean loaded;
        int gaugeAutoShift = PlayerConfig.GAUGEAUTOSHIFT_NONE;
        int bottomShiftableGauge;
        String systemConfigPath = "";
        String playerConfigPath = "";
        String source = "";
        boolean snapshotPresent;
        int snapshotAppliedFields;
        int snapshotErrorCount;
        String snapshotFirstError = "";
    }

    private static final class ShellSummary {
        boolean playerConstructed;
        boolean judgeInitialized;
        boolean keyinputInitialized;
        boolean lanePropertyInitialized;
        boolean fakeBgaInstalled;
        boolean fakePlaySkinInstalled;
        boolean gaugePresent;
        int gaugeType = -1;
        int gaugeTypeLength = -1;
        float gaugeValue = -1.0f;
        int scoreNotes;
        String scoreSha256 = "";
        String scorePlaymode = "";
        int judgeCountPg;
        int judgeCountGr;
        int judgeCountGd;
        int judgeCountBd;
        int judgeCountPr;
        int judgeCountMs;
        String replayMode = "";
        String originalMode = "";
        String effectiveMode = "";
        int effectiveTotalNotes;
        String effectiveSha256 = "";
        String failureClass = "";
        String failureMessage = "";

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("player_constructed", playerConstructed);
            node.put("judge_initialized", judgeInitialized);
            node.put("keyinput_initialized", keyinputInitialized);
            node.put("lane_property_initialized", lanePropertyInitialized);
            node.put("fake_bga_installed", fakeBgaInstalled);
            node.put("fake_play_skin_installed", fakePlaySkinInstalled);
            node.put("replay_mode", replayMode);
            node.put("original_mode", originalMode);
            node.put("effective_mode", effectiveMode);
            node.put("effective_total_notes", effectiveTotalNotes);
            node.put("effective_sha256", effectiveSha256);
            node.put("gauge_present", gaugePresent);
            node.put("gauge_type", gaugeType);
            node.put("gauge_type_length", gaugeTypeLength);
            node.put("gauge_value", gaugeValue);
            node.put("score_notes", scoreNotes);
            node.put("score_sha256", scoreSha256);
            node.put("score_playmode", scorePlaymode);
            ObjectNode counts = node.putObject("initial_judge_counts");
            counts.put("pg", judgeCountPg);
            counts.put("gr", judgeCountGr);
            counts.put("gd", judgeCountGd);
            counts.put("bd", judgeCountBd);
            counts.put("pr", judgeCountPr);
            counts.put("ms", judgeCountMs);
            node.put("media_loaded", false);
            node.put("gui_created", false);
            node.put("failure_class", failureClass);
            node.put("failure_message", failureMessage);
            return node;
        }
    }
}
