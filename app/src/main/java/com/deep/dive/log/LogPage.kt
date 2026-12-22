package com.deep.dive.log

import com.deep.dive.BuildConfig.APP_NAME
import java.io.Writer

/**
 * The HTML side of a log session. A page is a head followed by one row per entry, never closed, so it can be appended
 * to; browsers close it themselves. What is logged comes from screens, web pages and servers: it is always escaped, and
 * only the page's own script may run (the nonce in its Content-Security-Policy).
 */
internal object LogPage {
    private const val HEADLINE_MAX = 600

    fun escape(s: String): String = buildString(s.length + 16) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(c)
        }
    }

    /** Streams HTML-escaped `s[start until end]` directly to [out] without intermediate String allocations. */
    private fun writeEscaped(out: Writer, s: String, start: Int = 0, end: Int = s.length) {
        var chunk = start
        var i = start
        while (i < end) {
            val rep = when (s[i]) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\'' -> "&#39;"
                else -> null
            }
            if (rep != null) {
                if (i > chunk) out.write(s, chunk, i - chunk)
                out.write(rep)
                chunk = i + 1
            }
            i++
        }
        if (end > chunk) out.write(s, chunk, end - chunk)
    }

    internal fun trimmedEnd(s: String): Int {
        var end = s.length
        while (end > 0 && s[end - 1].isWhitespace()) end--
        return end
    }

    internal fun firstLineEnd(s: String, limit: Int = s.length): Int {
        var i = 0
        while (i < limit) {
            val c = s[i]
            if (c == '\n' || c == '\r') return i
            i++
        }
        return limit
    }

    private fun hasNonWhitespace(s: String, start: Int, end: Int): Boolean {
        for (i in start until end) if (!s[i].isWhitespace()) return true
        return false
    }

    /** Streams one HTML row directly to [out] without allocating intermediate row or escaped body strings. */
    fun writeRow(out: Writer, at: String, entry: LogEntry, text: String, trace: String?, image: String?) {
        val bodyEnd = trimmedEnd(text)
        val firstEnd = firstLineEnd(text, bodyEnd)
        val headlineEnd = minOf(firstEnd, HEADLINE_MAX)
        val moreStart = when {
            firstEnd > HEADLINE_MAX -> 0
            firstEnd < bodyEnd && text[firstEnd] == '\r' && firstEnd + 1 < bodyEnd && text[firstEnd + 1] == '\n' -> firstEnd + 2
            firstEnd < bodyEnd && (text[firstEnd] == '\n' || text[firstEnd] == '\r') -> firstEnd + 1
            else -> firstEnd
        }
        out.write("<div class=\"e ")
        out.write(entry.level.code)
        if (entry.section) out.write(" s")
        out.write("\" data-t=\"")
        writeEscaped(out, entry.tag)
        out.write("\"><time title=\"thread ")
        writeEscaped(out, entry.thread)
        out.write("\">")
        out.write(at)
        out.write("</time><b>")
        writeEscaped(out, entry.tag)
        out.write("</b><div class=m><span>")
        writeEscaped(out, text, 0, headlineEnd)
        out.write("</span>")
        if (moreStart < bodyEnd && hasNonWhitespace(text, moreStart, bodyEnd)) {
            out.write("<details><summary>")
            out.write((bodyEnd - moreStart).toString())
            out.write(" more characters</summary><pre>")
            writeEscaped(out, text, moreStart, bodyEnd)
            out.write("</pre></details>")
        }
        if (trace != null) {
            val traceEnd = trimmedEnd(trace)
            val traceFirstEnd = minOf(firstLineEnd(trace, traceEnd), HEADLINE_MAX)
            out.write("<details><summary>")
            writeEscaped(out, trace, 0, traceFirstEnd)
            out.write("</summary><pre>")
            writeEscaped(out, trace, 0, traceEnd)
            out.write("</pre></details>")
        }
        if (image != null) {
            out.write("<figure><img loading=lazy alt=\"\" src=\"")
            writeEscaped(out, image)
            out.write("\">")
            entry.touch?.let { writeMark(out, it) }
            out.write("</figure>")
        }
        out.write("</div></div>\n")
    }

    /** A ring where the finger went down, and a line to where it went up. */
    private fun writeMark(out: Writer, t: LogTouch) {
        val r = maxOf(t.width, t.height) / 40
        out.write("<svg viewBox=\"0 0 ")
        out.write(t.width.toString())
        out.write(' '.code)
        out.write(t.height.toString())
        out.write("\">")
        if (t.x2 != null && t.y2 != null) {
            out.write("<path d=\"M")
            out.write(t.x.toString())
            out.write(' '.code)
            out.write(t.y.toString())
            out.write('L'.code)
            out.write(t.x2.toString())
            out.write(' '.code)
            out.write(t.y2.toString())
            out.write("\"/>")
        }
        out.write("<circle cx=")
        out.write(t.x.toString())
        out.write(" cy=")
        out.write(t.y.toString())
        out.write(" r=")
        out.write(r.toString())
        out.write(" /></svg>")
    }

    fun head(title: String, nonce: String): String = """<!doctype html><html lang=en><head><meta charset=utf-8>
<meta name=viewport content="width=device-width,initial-scale=1">
<meta http-equiv=Content-Security-Policy content="default-src 'none'; img-src 'self' file:; style-src 'unsafe-inline'; script-src 'nonce-$nonce'">
<title>$APP_NAME log ${escape(title)}</title>
<style>$STYLE</style>
<script nonce="$nonce">$SCRIPT</script>
</head><body>
<header><strong>$APP_NAME log</strong> <span>${escape(title)}</span><div id=bar></div><div id=tags></div></header>
<nav id=runs></nav>
"""

    const val STYLE = """
:root{color-scheme:light dark;--bg:#fff;--fg:#16181d;--sub:#69707d;--line:#e6e8ec;--soft:#f4f5f7;--warn:#8a5200;--warnbg:#fff6e5;--err:#b3152e;--errbg:#ffecef;--run:#0b57d0}
@media(prefers-color-scheme:dark){:root{--bg:#0e1014;--fg:#e8eaee;--sub:#8f97a6;--line:#232733;--soft:#181b22;--warn:#ffc46b;--warnbg:#2a2113;--err:#ff8c9d;--errbg:#33151b;--run:#8ab4ff}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:13px/1.5 system-ui,sans-serif}
header{position:sticky;top:0;z-index:2;background:var(--bg);border-bottom:1px solid var(--line);padding:10px 12px}header span{color:var(--sub)}
#bar,#tags{display:flex;flex-wrap:wrap;gap:6px;margin-top:8px}#tags{max-height:76px;overflow:auto}
button,input{font:inherit;color:var(--fg);background:var(--soft);border:1px solid var(--line);border-radius:8px;padding:5px 10px;min-height:32px}
button.on{border-color:var(--run);color:var(--run)}button.off{opacity:.4;text-decoration:line-through}input{flex:1;min-width:140px}
#runs{padding:8px 12px;display:grid;gap:4px}#runs a{color:var(--run);overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.e{display:grid;grid-template-columns:92px 84px 1fr;gap:8px;padding:4px 12px;border-bottom:1px solid var(--line);scroll-margin-top:170px}
.e time{color:var(--sub);font:12px/1.6 ui-monospace,monospace}.e b{font-weight:600;color:var(--sub);overflow:hidden;text-overflow:ellipsis}
.m{min-width:0;overflow-wrap:anywhere}.m>span{display:block}.V .m>span{color:var(--sub)}.W{background:var(--warnbg)}.W .m>span{color:var(--warn)}
.E{background:var(--errbg)}.E .m>span{color:var(--err);font-weight:600}.s{border-top:3px solid var(--run);padding-top:10px}.s .m>span{color:var(--run);font-size:15px;font-weight:600}
pre{margin:6px 0;padding:8px 10px;background:var(--soft);border-radius:8px;white-space:pre-wrap;overflow-wrap:anywhere;font:12px/1.5 ui-monospace,monospace;max-height:70vh;overflow:auto}
summary{cursor:pointer;color:var(--sub);padding:2px 0}figure{position:relative;display:block;width:fit-content;margin:6px 0;cursor:zoom-in}
figure img{display:block;height:320px;min-width:60px;border:1px solid var(--line);border-radius:8px}figure.big img{height:auto;max-width:100%}figure.big{cursor:zoom-out}
svg{position:absolute;inset:0;width:100%;height:100%}circle{fill:#ff2d5533;stroke:#ff2d55;stroke-width:8}path{stroke:#ff2d55;stroke-width:10;fill:none}
body.noshots figure{display:none}body.problems .e:not(.W):not(.E):not(.s){display:none}.e.hide{display:none}.e.now{outline:2px solid var(--run);outline-offset:-2px}
@media(max-width:640px){header{position:static}.e{scroll-margin-top:8px;grid-template-columns:auto 1fr;gap:0 8px}.m{grid-column:1/-1}}
"""

    private const val SCRIPT = """
addEventListener('DOMContentLoaded',()=>{
const q=(s,r=document)=>[...r.querySelectorAll(s)],all=q('.e'),bar=document.getElementById('bar'),tags=document.getElementById('tags'),body=document.body;
const button=(text,on,to=bar)=>{const b=document.createElement('button');b.textContent=text;b.onclick=()=>on(b);to.append(b);return b};
const bad=all.filter(e=>e.classList.contains('E')||e.classList.contains('W'));
button('Problems only ('+bad.length+')',b=>b.classList.toggle('on',body.classList.toggle('problems')));
let at=-1;button('Next problem',()=>{const l=bad.filter(e=>e.offsetParent);if(!l.length)return;q('.now').forEach(e=>e.classList.remove('now'));at=(at+1)%l.length;l[at].classList.add('now');l[at].scrollIntoView({block:'center'})});
button('Screenshots',b=>b.classList.toggle('on',!body.classList.toggle('noshots'))).classList.add('on');
button('Newest',()=>scrollTo(0,document.documentElement.scrollHeight));
const off=new Set,find=document.createElement('input');find.type='search';find.placeholder='Search';bar.append(find);
const apply=()=>{const w=find.value.toLowerCase();for(const e of all)e.classList.toggle('hide',off.has(e.dataset.t)||(w!==''&&!e.textContent.toLowerCase().includes(w)))};
let wait;find.oninput=()=>{clearTimeout(wait);wait=setTimeout(apply,200)};
const count={};for(const e of all)count[e.dataset.t]=(count[e.dataset.t]||0)+1;
for(const t of Object.keys(count).sort())button(t+' '+count[t],b=>{off.has(t)?off.delete(t):off.add(t);b.classList.toggle('off',off.has(t));apply()},tags);
q('.s').forEach((e,i)=>{e.id='run'+i;const a=document.createElement('a');a.href='#run'+i;a.textContent=e.querySelector('time').textContent.slice(0,8)+'  '+e.querySelector('span').textContent;document.getElementById('runs').append(a)});
addEventListener('click',e=>{const f=e.target.closest&&e.target.closest('figure');if(f)f.classList.toggle('big')});
});
"""
}
