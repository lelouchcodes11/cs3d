package com.lagradost.desktop.runtime;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Bridges Android (AOSP) {@code org.json} string-coercion semantics for {@code getString} calls
 * rewritten out of translated {@code .cs3} extension DEX bytecode by
 * {@link com.lagradost.desktop.dex.DexConverter}.
 * <p>
 * Maven {@code org.json:json} throws {@link JSONException} whenever {@code getString} encounters a
 * non-{@link String} value (such as a {@link Number}, {@link Boolean}, or {@link JSONObject#NULL}),
 * whereas AOSP {@code org.json.JSON.toString} coerces any non-null value via
 * {@link String#valueOf(Object)}. Rewriting only translated extension calls keeps desktop host
 * {@code org.json} behavior unchanged.
 */
public final class OrgJsonBridge {
    private OrgJsonBridge() {
    }

    public static String getString(JSONObject obj, String name) throws JSONException {
        Object value = obj.get(name);
        if (value instanceof String) {
            return (String) value;
        }
        if (value == null) {
            throw new JSONException("Value null at " + name + " cannot be converted to String");
        }
        return String.valueOf(value);
    }

    public static String getString(JSONArray arr, int index) throws JSONException {
        Object value = arr.get(index);
        if (value instanceof String) {
            return (String) value;
        }
        if (value == null) {
            throw new JSONException("Value null at " + index + " cannot be converted to String");
        }
        return String.valueOf(value);
    }
}
