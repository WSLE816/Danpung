// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * GitHub 응답과 BUILD_RECEIPT.json을 읽는 엄격한 JSON 판독기. 결과는 Map, List, String, Boolean, Long, Double 또는 null이다.
 * org.json은 같은 이름의 뒤쪽 값을 조용히 고르고 끝에 붙은 내용도 받아들이므로 지문을 읽는 데 쓰지 않는다.
 */
final class UpdateJson {
    private static final int DEPTH = 16;
    private final String text;
    private int at;

    private UpdateJson(String text) { this.text = text; }

    static Object parse(String text) throws UpdateFailure {
        UpdateJson in = new UpdateJson(text);
        Object value = in.value(0);
        in.space();
        if (in.at != text.length()) throw in.bad();
        return value;
    }

    private UpdateFailure bad() { return new UpdateFailure("data"); }

    private void space() {
        while (at < text.length() && " \t\r\n".indexOf(text.charAt(at)) >= 0) at++;
    }

    private char next() throws UpdateFailure {
        if (at >= text.length()) throw bad();
        return text.charAt(at++);
    }

    /** 빈칸을 건너뛰고 다음 글자가 c면 지나간다. */
    private boolean skip(char c) {
        space();
        if (at >= text.length() || text.charAt(at) != c) return false;
        at++;
        return true;
    }

    private Object value(int depth) throws UpdateFailure {
        if (depth > DEPTH) throw bad();
        if (skip('{')) return object(depth);
        if (skip('[')) return array(depth);
        if (skip('"')) return string();
        int start = at;
        while (at < text.length() && "+-.0123456789abcdefghijklmnopqrstuvwxyzE".indexOf(text.charAt(at)) >= 0) at++;
        String word = text.substring(start, at);
        if ("true".equals(word)) return Boolean.TRUE;
        if ("false".equals(word)) return Boolean.FALSE;
        if ("null".equals(word)) return null;
        if (word.length() > 40 || !word.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) throw bad();
        if (word.matches("-?[0-9]{1,18}")) return Long.valueOf(word);
        return Double.valueOf(word);
    }

    private Map<String, Object> object(int depth) throws UpdateFailure {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (skip('}')) return out;
        do {
            if (!skip('"')) throw bad();
            String key = string();
            if (!skip(':') || out.containsKey(key)) throw bad();
            out.put(key, value(depth + 1));
        } while (skip(','));
        if (!skip('}')) throw bad();
        return out;
    }

    private List<Object> array(int depth) throws UpdateFailure {
        List<Object> out = new ArrayList<Object>();
        if (skip(']')) return out;
        do out.add(value(depth + 1)); while (skip(','));
        if (!skip(']')) throw bad();
        return out;
    }

    private String string() throws UpdateFailure {
        StringBuilder out = new StringBuilder();
        while (true) {
            char c = next();
            if (c == '"') return out.toString();
            if (c < ' ') throw bad();
            if (c != '\\') { out.append(c); continue; }
            c = next();
            int plain = "\"\\/bfnrt".indexOf(c);
            if (plain >= 0) out.append("\"\\/\b\f\n\r\t".charAt(plain));
            else if (c == 'u') {
                int code = 0;
                for (int i = 0; i < 4; i++) {
                    int digit = "0123456789abcdef".indexOf(Character.toLowerCase(next()));
                    if (digit < 0) throw bad();
                    code = code * 16 + digit;
                }
                out.append((char) code);
            } else throw bad();
        }
    }
}
