package org.oraja.headlessprobe;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

public final class TextEncodingGuardSelfTest {
    private TextEncodingGuardSelfTest() {
    }

    public static void main(String[] args) {
        Map<String, String> options = parseArgs(args);
        Path beatorajaHome = Paths.get(options.getOrDefault("beatoraja-home", "D:\\beatoraja"));
        int failures = 0;

        failures += expect("YATA(挻抧崠媺)", "YATA(超地獄級)");
        failures += expect("AcceptAdvent-Border of Life-(棎傟嶇偒)", "AcceptAdvent-Border of Life-(乱れ咲き)");
        failures += expect("おジャ魔女でBANBAN！(Pop-mix)(偔偦傆傔傫♪)", "おジャ魔女でBANBAN！(Pop-mix)(くそふめん♪)");
        failures += expect("事象の地平 [帠審偺廔寢]", "事象の地平 [事件の終結]");
        failures += expect("夜桜 -幍怓嶗-", "夜桜 -七色桜-");

        failures += expectDb(beatorajaHome, "9c082c8c2f4a6568ed53ba9f3f96da884820e4f128a9f87bbf32f5b854e07332", "YATA(超地獄級)");
        failures += expectDb(beatorajaHome, "0ea22ed85a3de09fb568eac217a16eacf563c7268a43740eb5b4c411fdc481eb", "AcceptAdvent-Border of Life-(乱れ咲き)");
        failures += expectDb(beatorajaHome, "2bf3e6b6e22abfa2de1994d8a8d51dbb40845b5d34195031393c3ee19dea30c7", "おジャ魔女でBANBAN！(Pop-mix)(くそふめん♪)");
        failures += expectDb(beatorajaHome, "4712d83b2d0b6a11575ef483a48a076992fe12e19eedb2123605e818d6328b82", "事象の地平 [事件の終結]");
        failures += expectDb(beatorajaHome, "279be1851025dbcddaf803bd3a04990664149b6b224c2ad19115cd2390733f38", "夜桜 -七色桜-");

        if (failures > 0) {
            System.err.println("[FAIL] text encoding guard failures=" + failures);
            System.exit(2);
        }
        System.out.println("[OK] text encoding guard self-test passed.");
    }

    private static int expect(String input, String expected) {
        String actual = TextEncodingGuard.sanitize(input);
        if (!expected.equals(actual)) {
            System.err.println("[FAIL] guard input=" + input + " expected=" + expected + " actual=" + actual);
            return 1;
        }
        return 0;
    }

    private static int expectDb(Path beatorajaHome, String sha256, String expectedFullTitle) {
        SongDataMetadata.Metadata metadata = SongDataMetadata.findBySha256(beatorajaHome, sha256);
        String actual = metadata.fullTitle();
        if (!metadata.found || !expectedFullTitle.equals(actual)) {
            System.err.println("[FAIL] db sha256=" + sha256 + " source=" + metadata.source
                    + " error=" + metadata.error + " expected=" + expectedFullTitle + " actual=" + actual);
            return 1;
        }
        return 0;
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
}
