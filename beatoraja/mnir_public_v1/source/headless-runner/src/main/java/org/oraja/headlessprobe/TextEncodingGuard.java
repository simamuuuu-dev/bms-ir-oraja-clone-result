package org.oraja.headlessprobe;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;

public final class TextEncodingGuard {
    private static final Charset CP932 = Charset.forName("windows-31j");
    private static final Charset GBK = Charset.forName("GBK");
    private static final String GBK_MISDECODE_SIGNATURE =
            "挻抧崠媺棎傟嶇偒偔偦傆傔傫帠審偺廔寢幍怓嶗";
    private static final String COMMON_JAPANESE_SIGNAL =
            "超地獄級乱咲事事件終結七色桜夜地平魔女十六分常和洋折衷盥回";

    private TextEncodingGuard() {
    }

    public static String sanitize(String value) {
        if (value == null || value.isEmpty()) {
            return value == null ? "" : value;
        }
        return repairSuspiciousRuns(value);
    }

    public static boolean isRepaired(String value) {
        return !sanitize(value).equals(value == null ? "" : value);
    }

    private static String repairCp932DecodedAsGbk(String value) {
        try {
            byte[] bytes = encodeStrict(GBK, value);
            return CP932.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException | RuntimeException ignored) {
            return value;
        }
    }

    private static String repairSuspiciousRuns(String value) {
        StringBuilder out = new StringBuilder(value.length());
        boolean changed = false;
        int i = 0;
        while (i < value.length()) {
            char c = value.charAt(i);
            if (!isSignatureChar(c)) {
                out.append(c);
                i++;
                continue;
            }
            int start = i;
            while (i < value.length() && isSignatureChar(value.charAt(i))) {
                i++;
            }
            String run = value.substring(start, i);
            String repaired = repairCp932DecodedAsGbk(run);
            if (shouldUseRepair(run, repaired)) {
                out.append(repaired);
                changed = true;
            } else {
                out.append(run);
            }
        }
        return changed ? out.toString() : value;
    }

    private static byte[] encodeStrict(Charset charset, String value) throws CharacterCodingException {
        ByteBuffer buffer = charset.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(value));
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    private static boolean shouldUseRepair(String original, String repaired) {
        if (original.equals(repaired)) {
            return false;
        }
        int signature = signatureScore(original);
        if (signature >= 2 && japaneseScore(repaired) >= japaneseScore(original)) {
            return true;
        }
        return signature >= 1 && japaneseScore(repaired) >= japaneseScore(original) + 4;
    }

    private static int signatureScore(String value) {
        int score = 0;
        for (int i = 0; i < value.length(); i++) {
            if (GBK_MISDECODE_SIGNATURE.indexOf(value.charAt(i)) >= 0) {
                score++;
            }
        }
        return score;
    }

    private static boolean isSignatureChar(char c) {
        return GBK_MISDECODE_SIGNATURE.indexOf(c) >= 0;
    }

    private static int japaneseScore(String value) {
        int score = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c >= '\u3040' && c <= '\u309f') || (c >= '\u30a0' && c <= '\u30ff')) {
                score += 3;
            } else if (COMMON_JAPANESE_SIGNAL.indexOf(c) >= 0) {
                score += 2;
            } else if ("々〆ヶー・、。！？（）()[]［］【】「」『』～〜".indexOf(c) >= 0) {
                score++;
            }
        }
        return score;
    }
}
