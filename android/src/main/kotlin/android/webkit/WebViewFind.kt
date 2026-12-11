package android.webkit

import org.json.JSONObject
import org.json.JSONTokener

/**
 * Shared DOM TreeWalker find-in-page scripts and result parsing for desktop WebView engines
 * (WebView2Engine and JcefWebViewEngine).
 */
internal object WebViewFind {
    const val MAX_QUERY_LENGTH = 1_000

    fun findScript(text: String): String {
        val quoted = JSONObject.quote(text)
        return """
            (function(q) {
              var st = window.__cs3dFind || (window.__cs3dFind = { query: '', matches: [], index: -1 });
              st.query = q;
              st.matches = [];
              st.index = -1;
              if (!q || !document.body) return JSON.stringify({ active: 0, count: 0 });
              var needle = q.toLowerCase();
              var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, {
                acceptNode: function(n) {
                  var p = n.parentElement;
                  if (!p) return NodeFilter.FILTER_REJECT;
                  var tag = p.tagName;
                  if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'NOSCRIPT') return NodeFilter.FILTER_REJECT;
                  return NodeFilter.FILTER_ACCEPT;
                }
              });
              var node;
              while ((node = walker.nextNode())) {
                var val = node.nodeValue;
                if (!val) continue;
                var lower = val.toLowerCase();
                var pos = 0;
                while ((pos = lower.indexOf(needle, pos)) !== -1) {
                  st.matches.push({ node: node, start: pos, end: pos + needle.length });
                  pos += needle.length;
                }
              }
              if (st.matches.length > 0) {
                st.index = 0;
                try {
                  var m = st.matches[0];
                  var r = document.createRange();
                  r.setStart(m.node, m.start);
                  r.setEnd(m.node, m.end);
                  var sel = window.getSelection();
                  if (sel) { sel.removeAllRanges(); sel.addRange(r); }
                  if (m.node.parentElement && m.node.parentElement.scrollIntoView) {
                    m.node.parentElement.scrollIntoView({ block: 'center', inline: 'nearest' });
                  }
                } catch (e) {}
              }
              return JSON.stringify({ active: st.matches.length > 0 ? st.index : 0, count: st.matches.length });
            })($quoted)
        """.trimIndent()
    }

    fun findNextScript(forward: Boolean): String = """
        (function(fwd) {
          var st = window.__cs3dFind;
          if (!st || !st.matches || st.matches.length === 0) return JSON.stringify({ active: 0, count: 0 });
          var n = st.matches.length;
          st.index = st.index < 0 ? (fwd ? 0 : n - 1) : ((st.index + (fwd ? 1 : -1)) % n + n) % n;
          try {
            var m = st.matches[st.index];
            var r = document.createRange();
            r.setStart(m.node, m.start);
            r.setEnd(m.node, m.end);
            var sel = window.getSelection();
            if (sel) { sel.removeAllRanges(); sel.addRange(r); }
            if (m.node.parentElement && m.node.parentElement.scrollIntoView) {
              m.node.parentElement.scrollIntoView({ block: 'center', inline: 'nearest' });
            }
          } catch (e) {}
          return JSON.stringify({ active: st.index, count: n });
        })($forward)
    """.trimIndent()

    fun clearMatchesScript(): String = """
        (function() {
          window.__cs3dFind = { query: '', matches: [], index: -1 };
          try { var sel = window.getSelection(); if (sel) sel.removeAllRanges(); } catch (e) {}
          return JSON.stringify({ active: 0, count: 0 });
        })()
    """.trimIndent()

    fun parseResult(raw: String?): Pair<Int, Int> {
        if (raw.isNullOrBlank() || raw == "null") return 0 to 0
        return runCatching {
            val first = JSONTokener(raw).nextValue()
            val obj = when (first) {
                is JSONObject -> first
                is String -> JSONObject(first)
                else -> return 0 to 0
            }
            val count = obj.optInt("count", 0).coerceAtLeast(0)
            val active = if (count == 0) 0 else obj.optInt("active", 0).coerceIn(0, count - 1)
            active to count
        }.getOrDefault(0 to 0)
    }
}
