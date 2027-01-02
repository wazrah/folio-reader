package com.folio.reader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Magnifier
import android.widget.OverScroller
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/** What [EpubView] shows: an EPUB, or the text of a PDF ([PdfText]). */
interface FlowSource {
    val title: String
    val spine: List<EpubBook.SpineItem>
    /** Every spine item is one designed page (some EPUBs). */
    val fixedLayout: Boolean
    fun spineIndexOf(path: String): Int
    /** Called on a background thread; null when there is no such file. */
    fun open(path: String): InputStream?
    fun mediaType(path: String): String
    fun chapterStart(i: Int): Double
    fun chapterWeight(i: Int): Double
    fun chapterTitle(i: Int): String?
    /** The entries of the contents that lead into chapter [i]. */
    fun entriesIn(i: Int): List<EpubBook.TocEntry> = emptyList()
    /** The one being read when [from]..[to] of chapter [i] is on screen; [starts]: where each of [entriesIn] begins. */
    fun entryAt(i: Int, starts: List<Int>?, from: Int, to: Int): EpubBook.TocEntry? = null
    /** The file of a chapter, in UTF-8. */
    fun chapterBytes(path: String): ByteArray? = open(path)?.use { it.readBytes() }
}

/**
 * Reflowable EPUB reading surface. One chapter at a time lives in a WebView, laid out into
 * screen-sized CSS columns (or a plain vertical page in scroll mode). Page turns are animated
 * by [TurnOverlay] from snapshots of the WebView, so curl / slide look the same as for PDFs.
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class EpubView(context: Context) : FrameLayout(context) {

    interface Listener {
        /**
         * [startFrac]/[endFrac]: how far through the chapter the screen starts / ends (0..1).
         * [place]: the word being read, to come back to (see [EpubView.place]). [seen]: what is on screen.
         */
        fun onPosition(chapter: Int, startFrac: Float, endFrac: Float, page: Int, pages: Int, place: Int, seen: Seen?)
        fun onMenuTap()
        fun onExternalLink(url: String)
        fun onLinkJump()
        fun onFailed(message: String)
        /**
         * Android has ended the process that draws the pages (memory ran out, or it crashed), and
         * this view with it: only [release] may be called now. Make a new one to go on.
         */
        fun onGone()
        /** A link leads to a file that isn't among the book's chapters. */
        fun onDeadLink() {}
        /** Text was picked (press and hold, then slide). [text] null = nothing is picked any more. */
        fun onPick(text: String?, anchor: RectF?) {}
        /** The footer was tapped: on its icon, or on the words beside it. */
        fun onFooterTap(icon: Boolean) {}
        /** A highlight was tapped; [anchor] is where it is on screen. */
        fun onMarkTap(id: String, anchor: RectF) {}
        /** A picture of a PDF's text was tapped: what follows [PICTURE_LINK] in its link. */
        fun onPicture(where: String) {}
        /** The button of a footnote in a PDF's text was tapped: what follows [NOTE_LINK] in its link. */
        fun onNote(where: String) {}
        /** Ctrl and the wheel, or two fingers on a trackpad: larger text (1) or smaller (-1). */
        fun onTextSize(d: Int) {}
        /** Chapter [chapter] takes [screens] screens with the present settings (see [countPages]). */
        fun onCounted(chapter: Int, screens: Int) {}
    }

    /**
     * What is on screen. For a PDF's text also where it is in the PDF: the first word ([page],
     * [ch]), the last ([lastPage], [lastCh]) and the one being read ([placePage], [placeCh]); the
     * pages are -1 for an EPUB. [shown]: the bookmarks on screen, as indexes into the list given
     * to [setNotes].
     */
    class Seen(
        val place: Int, val page: Int, val ch: Int, val lastPage: Int, val lastCh: Int, val shown: List<Int>,
        val placePage: Int, val placeCh: Int,
    )

    /** Words for the footer instead of the chapter's title and the percentage. */
    class Footer(val lead: String, val trail: String, val icon: LineIcon.Kind?)

    class Config {
        var zoom = 100
        var font = 1          // 0 publisher, 1 serif, 2 sans
        var spacing = 1       // 0 tight, 1 normal, 2 loose
        var margins = 1       // 0 narrow, 1 normal, 2 wide
        var scroll = false
        var pagesSetting = 0  // 0 auto, 1 one, 2 two (3 = mix -> treated as auto)
        var rtl = false
        var turnStyle = ReaderView.TURN_CURL
        var paper = Color.WHITE
        var ink = Color.BLACK
        var link = 0xFF6B7F6E.toInt()
        var dark = false
        var grayscale = false
        var texture = false
        /** Highlighter colours, for a PDF's text. */
        var marks = IntArray(0)
    }

    private sealed class Target {
        object Start : Target()
        object End : Target()
        class Frac(val f: Float) : Target()
        class Anchor(val id: String) : Target()
        /** A place search found: the [nth] of [of] matches in the chapter, [pos] of the way through its text. */
        class Find(val nth: Int, val of: Int, val pos: Float) : Target()
        /** The word [place] characters into the chapter; [f] if that can't be found. */
        class Place(val place: Int, val f: Float) : Target()
        /** Character [ch] of a PDF's page; up to [end]: a place search found, to mark. */
        class Source(val page: Int, val ch: Int, val end: Int = -1) : Target()
    }

    companion object {
        const val HOST = "folio.book"
        /** Say that a chapter is opening when it takes longer than this (ms). */
        private const val SLOW = 500L

        private const val SETUP_JS = """
window.__folio = (function(){
  var st = {W: 1, H: 1, cols: 1, scroll: false, rtl: false};
  function styleEl(){
    var e = document.getElementById('__folio_css');
    if (!e) { e = document.createElementNS('http://www.w3.org/1999/xhtml', 'style'); e.id = '__folio_css'; (document.head || document.documentElement).appendChild(e); }
    return e;
  }
  function apply(c){
    // Size comes from Android: innerWidth/innerHeight inflate once columns overflow sideways.
    var W = c.W, H = c.H;
    st.W = W; st.H = H; st.cols = c.cols; st.scroll = c.scroll; st.paper = c.paper; st.k = false;
    document.documentElement.style.removeProperty('background-color');
    var s = 'html{--link:' + c.link + ';background:' + c.paper + ' !important;-webkit-text-size-adjust:100% !important;}';
    s += 'body{background:transparent !important;}';
    if (!c.fxl) {
      s += 'html,body,*{color:' + c.ink + ' !important;}';
      s += '*{background-color:transparent !important;border-color:' + c.line + ' !important;}';
      s += 'a,a *{color:' + c.link + ' !important;}';
      if (c.font) s += 'body,body *:not(code):not(pre):not(kbd):not(samp):not(tt){font-family:' + c.font + ' !important;}';
      s += 'p,li,dd,dt,blockquote,div,td{line-height:' + c.lh + ' !important;}';
      s += 'img,svg,video,image{max-width:100% !important;}';
      s += 'img{height:auto !important;}';
      s += 'body{overflow-wrap:break-word;}'; // a web address longer than the line
      s += 'pre{white-space:pre-wrap !important;word-wrap:break-word !important;}';
      s += 'table{max-width:100% !important;}';
      var f = [];
      if (c.gray) f.push('grayscale(1)');
      if (c.dim) f.push('brightness(.85)');
      if (f.length) s += 'img,svg,video{filter:' + f.join(' ') + ' !important;}';
      // the tables of a PDF: their white takes the colour of the paper, on dark paper their ink turns light
      if (c.dim) f.unshift('invert(1) hue-rotate(180deg)');
      s += '.folio-table svg{filter:' + (f.join(' ') || 'none') + ' !important;mix-blend-mode:' + (c.dim ? 'screen' : 'multiply') + ';}';
      if (!c.scroll) {
        var cw = W / c.cols - 2 * c.mx;
        // The page never gets wider than the screen: html clips, and body is its own scroller,
        // so Chrome has no wide content to zoom out to (which would break page alignment).
        s += 'html{height:' + H + 'px !important;width:' + W + 'px !important;margin:0 !important;padding:0 !important;overflow:hidden !important;}';
        s += 'body{margin:0 !important;box-sizing:border-box !important;height:' + H + 'px !important;min-height:0 !important;max-height:none !important;'
          + 'width:' + W + 'px !important;max-width:none !important;overflow:hidden !important;'
          + 'padding:' + c.mt + 'px ' + c.mx + 'px ' + c.mb + 'px ' + c.mx + 'px !important;'
          + 'column-width:' + cw + 'px !important;column-gap:' + (2 * c.mx) + 'px !important;column-fill:auto !important;}';
        s += 'img,svg,video{max-height:' + (H - c.mt - c.mb - 8) + 'px !important;object-fit:contain;}';
        s += 'img,figure,table{break-inside:avoid;}';
      } else {
        s += 'html,body{height:auto !important;max-height:none !important;overflow:visible !important;}';
        s += 'body{margin:0 !important;padding:' + c.mt + 'px ' + c.mx + 'px ' + (c.mb + 40) + 'px ' + c.mx + 'px !important;}';
      }
    } else {
      var vw = W, vh = H, m = document.querySelector('meta[name=viewport]');
      if (m) {
        var cc = m.getAttribute('content') || '';
        var mw = /width\s*=\s*(\d+)/.exec(cc), mh = /height\s*=\s*(\d+)/.exec(cc);
        if (mw) vw = +mw[1]; if (mh) vh = +mh[1];
      }
      var k = Math.min(W / vw, H / vh);
      st.fx = {k: k, l: (W - vw * k) / 2, t: (H - vh * k) / 2, w: vw * k, h: vh * k, z: 1, x: 0, y: 0};
      document.documentElement.style.removeProperty('transform');
      s += 'html{width:' + vw + 'px !important;height:' + vh + 'px !important;overflow:hidden !important;transform-origin:0 0;'
        + 'transform:translate(' + ((W - vw * k) / 2) + 'px,' + ((H - vh * k) / 2) + 'px) scale(' + k + ');}';
      s += 'body{margin:0 !important;}';
    }
    s += '::highlight(folio-hits){background-color:' + c.hits + ';}::highlight(folio-hit){background-color:' + c.hit + ';}';
    s += '::highlight(folio-pick){background-color:' + c.pick + ';}';
    if (c.marks) for (var i = 0; i < c.marks.length; i++) s += '::highlight(folio-mark' + i + '){background-color:' + c.marks[i] + ';}';
    styleEl().textContent = s;
    st.rtl = !c.scroll && getComputedStyle(document.body || document.documentElement).direction === 'rtl';
    return 1;
  }
  function scroller(){ return document.body || document.documentElement; }
  function info(){
    var d = document.documentElement, b = document.body;
    var sw = st.scroll ? d.scrollWidth : scroller().scrollWidth;
    var pages = st.scroll || st.fx ? 1 : Math.max(1, Math.ceil((sw - 1) / st.W));
    var dh = Math.max(d.scrollHeight, b ? b.scrollHeight : 0);
    return [pages, document.getElementsByTagName('parsererror').length, dh, st.H, st.W, st.rtl ? 1 : 0];
  }
  function go(p, o){ scroller().scrollLeft = st.rtl ? -p * st.W : p * st.W; st.p = p; return where(o); }
  // page p is still the one on screen: a new size of the screen can move it after it was put there. 1 if it had to be put back
  function hold(p){
    if (st.scroll || st.fx) return 0;
    var b = scroller(), x = Math.min(p * st.W, b.scrollWidth - b.clientWidth);
    if (Math.abs(Math.abs(b.scrollLeft) - x) < 2) return 0;
    go(p, -1);
    return 1;
  }
  // A change over the whole screen that nobody can see (the paper one step lighter or darker in its
  // last colour part): makes the engine draw the page anew.
  function fresh(){
    st.k = !st.k;
    var v = parseInt(st.paper.slice(1), 16), n = st.k ? ((v & 255) ? v - 1 : v + 1) : v;
    document.documentElement.style.setProperty('background-color', '#' + ('00000' + n.toString(16)).slice(-6), 'important');
    return 1;
  }
  function scrollFrac(f){ window.scrollTo(0, f * document.documentElement.scrollHeight); return 1; }
  // ---- the place being read: how many characters into the chapter's text the first word on screen is.
  // The same words have the same number however the chapter is laid out, so it survives folding,
  // turning the phone and new text sizes, which a page number does not. ----
  var tx = null;
  function texts(){
    if (tx) return tx;
    var root = document.body || document.documentElement, at = 0, n;
    tx = {n: [], s: [], size: 0};
    var w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    while ((n = w.nextNode())) {
      var t = (n.parentNode.localName || '').toLowerCase();
      if (t === 'style' || t === 'script' || t === 'title' || t === 'noscript') continue;
      if (/\S/.test(n.data)) { tx.n.push(n); tx.s.push(at); }
      at += n.data.length;
    }
    tx.size = at;
    return tx;
  }
  var one = document.createRange();
  function boxAt(n, i){
    var c = n.data.charCodeAt(i);
    if (c >= 0xDC00 && c < 0xE000 && i > 0) i--;
    one.setStart(n, i); one.setEnd(n, Math.min(n.data.length, i + (c >= 0xD800 && c < 0xE000 ? 2 : 1)));
    var r = one.getClientRects();
    return r.length ? r[0] : null;
  }
  // which screen a box is on, or (scrolling) how far down the chapter it is
  function spot(r){
    if (st.scroll) return r.top + window.scrollY;
    var x = r.left + r.width / 2 + scroller().scrollLeft;
    return st.rtl ? Math.floor((st.W - 1 - x) / st.W) : Math.floor(x / st.W);
  }
  // the spot of character i of text k, or of the next one that is drawn (spaces at a line's end are not)
  function spotOf(k, i, back){
    var n = tx.n[k], end = n.data.length;
    for (var j = i, t = 0; j >= 0 && j < end && t < 40; j += back ? -1 : 1, t++) { var r = boxAt(n, j); if (r) return spot(r); }
    return null;
  }
  // the first character at or after a spot: [text, character], or null past the end
  function firstFrom(p){
    texts();
    var lo = 0, hi = tx.n.length;
    while (lo < hi) {
      var m = (lo + hi) >> 1, v = null, q = m;
      while (q < hi && (v = spotOf(q, tx.n[q].data.length - 1, true)) === null) q++;
      if (v === null) hi = m; else if (v < p) lo = q + 1; else hi = m;
    }
    while (lo < tx.n.length && spotOf(lo, tx.n[lo].data.length - 1, true) === null) lo++;
    if (lo >= tx.n.length) return null;
    var a = 0, b = tx.n[lo].data.length - 1;
    while (a < b) { var c = (a + b) >> 1, u = spotOf(lo, c); if (u !== null && u < p) a = c + 1; else b = c; }
    while (a < tx.n[lo].data.length - 1 && !boxAt(tx.n[lo], a)) a++;
    return [lo, a];
  }
  function offOf(f){ return f ? tx.s[f[0]] + f[1] : texts().size; }
  function textAt(o){
    texts();
    var lo = 0, hi = tx.n.length - 1;
    while (lo < hi) { var m = (lo + hi + 1) >> 1; if (tx.s[m] <= o) lo = m; else hi = m - 1; }
    return tx.n.length ? [lo, Math.max(0, Math.min(tx.n[lo].data.length - 1, o - tx.s[lo]))] : null;
  }
  // the page character o is on; scrolling: put its line at the top. -1 when it isn't drawn.
  function pageOf(o){
    var f = textAt(o), v = f && spotOf(f[0], f[1]);
    if (f && v === null) v = spotOf(f[0], f[1], true);
    if (v === null || v === undefined) return -1;
    if (st.scroll) { window.scrollTo(0, Math.max(0, v - 6)); return 0; }
    return v;
  }
  // ---- text that comes from a PDF: data-m says which page and character each stretch is from ----
  var rs = null;
  function runs(){
    if (rs) return rs;
    rs = [];
    texts();
    for (var k = 0, was = null; k < tx.n.length; k++) {
      var e = tx.n[k].parentNode.closest ? tx.n[k].parentNode.closest('[data-m]') : null;
      if (!e || e === was) continue; // the buttons of footnotes cut a paragraph into several texts
      was = e;
      var m = e.getAttribute('data-m').split(';'), len = e.textContent.length;
      for (var i = 0; i < m.length; i++) {
        var q = m[i].split(','), a = +q[0], z = i + 1 < m.length ? +m[i + 1].split(',')[0] : len;
        rs.push({o: tx.s[k] + a, n: z - a, p: +q[1], c: +q[2]});
      }
    }
    return rs;
  }
  // [page, character] in the PDF of character o here
  function src(o){
    runs();
    if (!rs.length) return [-1, 0];
    var lo = 0, hi = rs.length - 1;
    while (lo < hi) { var m = (lo + hi + 1) >> 1; if (rs[m].o <= o) lo = m; else hi = m - 1; }
    var r = rs[lo];
    return [r.p, r.c + Math.max(0, Math.min(o - r.o, r.n - 1))];
  }
  // the other way round: where the words at character c of PDF page p are here
  function seek(p, c){
    runs();
    var after = null, before = null, later = null;
    for (var i = 0; i < rs.length; i++) {
      var r = rs[i];
      if (r.p === p) {
        if (c >= r.c && c < r.c + r.n) return r.o + c - r.c;
        if (r.c > c) { if (!after || r.c < after.c) after = r; } else if (!before || r.c > before.c) before = r;
      } else if (r.p > p && (!later || r.p < later.p)) later = r;
    }
    if (c <= 0) before = null;
    var b = after || later;
    return b ? b.o : before ? before.o + before.n - 1 : rs.length ? rs[rs.length - 1].o : 0;
  }
  // what is on screen: [place, PDF page and character there, and those of the last word, bookmarks shown,
  // PDF page and character of the word at held (or of the first one), first and last character on screen]
  function where(held){
    var a = st.scroll ? window.scrollY - 2 : st.p || 0, f = firstFrom(a);
    var g = firstFrom(st.scroll ? window.scrollY + st.H - 24 : a + 1);
    var o = offOf(f), e = Math.max(o, offOf(g) - 1), out = [o], s = src(o), t = src(e), shown = [];
    if (!f || g && !st.scroll && g[0] === f[0] && g[1] === f[1]) out[0] = -1; // no words here (a picture alone)
    if (s[0] >= 0) for (var i = 0; i < bms.length; i++) {
      var b = seek(bms[i][0], Math.max(0, bms[i][1]));
      if (b < o || b > e) continue;
      var h = textAt(b), r = h && boxAt(tx.n[h[0]], h[1]);
      if (r) shown.push([i, Math.round(r.left), Math.round(r.top), Math.round(r.bottom), rtlAt(tx.n[h[0]]) ? 1 : 0]);
    }
    return out.concat(s, t, [shown], held >= 0 ? src(held) : s, [o, e]);
  }
  // ---- bookmarks and highlights kept on a PDF's own characters ----
  var bms = [], hls = [];
  function spans(p, a, b){
    runs();
    var out = [];
    for (var i = 0; i < rs.length; i++) {
      var r = rs[i], x = Math.max(a, r.c), y = Math.min(b, r.c + r.n);
      if (r.p !== p || x >= y) continue;
      var s = r.o + x - r.c, z = r.o + y - r.c, l = out[out.length - 1];
      if (l && s - l[1] <= 1 && s >= l[1]) l[1] = z; else out.push([s, z]);
    }
    return out;
  }
  function rangeOf(s, z){
    var a = textAt(s), b = textAt(z - 1), r = document.createRange();
    r.setStart(tx.n[a[0]], a[1]); r.setEnd(tx.n[b[0]], b[1] + 1);
    return r;
  }
  // marks: [id, colour, page, from, to]; pages: [page, character]
  function notes(marks, pages){
    bms = pages; hls = [];
    if (!HL) return 0;
    for (var c = 0; c < 8; c++) CSS.highlights.delete('folio-mark' + c);
    var sets = {};
    for (var i = 0; i < marks.length; i++) {
      var m = marks[i], sp = spans(m[2], m[3], m[4]);
      for (var j = 0; j < sp.length; j++) {
        var r = rangeOf(sp[j][0], sp[j][1]);
        (sets[m[1]] || (sets[m[1]] = [])).push(r);
        hls.push([m[0], r]);
      }
    }
    for (var k in sets) { var h = new Highlight(); sets[k].forEach(function(r){ h.add(r); }); h.priority = -1; CSS.highlights.set('folio-mark' + k, h); }
    return 1;
  }
  // the highlight under (x, y): [id, left, top, right, bottom]
  function noteAt(x, y){
    for (var i = hls.length - 1; i >= 0; i--) {
      var q = hls[i][1].getClientRects();
      for (var j = 0; j < q.length; j++) {
        if (x < q[j].left - 3 || x > q[j].right + 3 || y < q[j].top - 3 || y > q[j].bottom + 3) continue;
        var b = [1e9, 1e9, -1e9, -1e9];
        for (var k = 0; k < q.length; k++) if (q[k].right > 0 && q[k].left < st.W && q[k].bottom > 0 && q[k].top < st.H) {
          b = [Math.min(b[0], q[k].left), Math.min(b[1], q[k].top), Math.max(b[2], q[k].right), Math.max(b[3], q[k].bottom)];
        }
        return [hls[i][0]].concat(b);
      }
    }
    return null;
  }
  // go to the words of a search result (characters a to b of PDF page p) and mark them
  function markSrc(p, a, b){
    var sp = spans(p, a, b);
    if (HL) {
      CSS.highlights.delete('folio-hit');
      if (sp.length) { var h = new Highlight(); sp.forEach(function(s){ h.add(rangeOf(s[0], s[1])); }); h.priority = 1; CSS.highlights.set('folio-hit', h); }
    }
    return sp.length ? sp[0][0] : seek(p, a);
  }
  // the picked words in the PDF: [page, from, to] for each page they are on
  function pickSrc(){
    if (!pk) return null;
    runs();
    function off(n, o){ var i = tx.n.indexOf(n); return i < 0 ? -1 : tx.s[i] + o; }
    var a = off(pk.r.startContainer, pk.r.startOffset), b = off(pk.r.endContainer, pk.r.endOffset), out = [];
    if (a < 0 || b < 0) return null;
    for (var i = 0; i < rs.length; i++) {
      var r = rs[i], x = Math.max(a, r.o), y = Math.min(b, r.o + r.n);
      if (x >= y) continue;
      var c = r.c + x - r.o, d = r.c + y - r.o, l = out[out.length - 1];
      if (l && l[0] === r.p) { l[1] = Math.min(l[1], c); l[2] = Math.max(l[2], d); } else out.push([r.p, c, d]);
    }
    return out;
  }
  // the first words from character o on
  function words(o, n){
    var f = textAt(o), s = '';
    if (!f) return '';
    for (var k = f[0], i = f[1]; k < tx.n.length && s.length < n; k++, i = 0) s += tx.n[k].data.substr(i, n * 2) + ' ';
    return s.replace(/[\u200B\s]+/g, ' ').trim();
  }
  function anchorPage(id){
    var e = document.getElementById(id);
    if (!e) { var n = document.getElementsByName(id); e = n && n[0]; }
    if (!e) return -1;
    var r = e.getBoundingClientRect();
    if (st.scroll) { window.scrollTo(0, Math.max(0, r.top + window.scrollY - 6)); return 0; }
    var x = r.left + scroller().scrollLeft;
    return st.rtl ? Math.floor((st.W - 1 - x) / st.W) : Math.floor(x / st.W);
  }
  // where in the chapter's text each of these places begins; -1 when it isn't there
  function anchors(ids){
    texts();
    return ids.map(function(id){
      if (id === null) return 0;
      var e = document.getElementById(id);
      if (!e) { var n = document.getElementsByName(id); e = n && n[0]; }
      if (!e) return -1;
      var lo = 0, hi = tx.n.length;
      while (lo < hi) { var m = (lo + hi) >> 1; if (e.compareDocumentPosition(tx.n[m]) & 20) hi = m; else lo = m + 1; }
      if (lo >= tx.n.length) return tx.size;
      var t = tx.n[lo].data, i = 0;
      while (i < t.length - 1 && /\s/.test(t.charAt(i))) i++;
      return tx.s[lo] + i;
    });
  }
  // ---- zoom, for a page of fixed layout: f times as large around (cx, cy), moved by (dx, dy).
  // The page is laid over the screen by a transform, so it is drawn anew at every size and stays sharp. ----
  function zoomBy(f, cx, cy, dx, dy){
    var b = st.fx;
    if (!b) return 1;
    var z = Math.max(1, Math.min(6, b.z * f)), r = z / b.z;
    b.x = cx - (cx - b.x) * r + dx; b.y = cy - (cy - b.y) * r + dy; b.z = z;
    // never past an edge; centred while there is room to spare
    function keep(at, base, size, room){
      var w = size * z, l = base * z + at;
      return (w <= room ? (room - w) / 2 : Math.max(room - w, Math.min(0, l))) - base * z;
    }
    b.x = keep(b.x, b.l, b.w, st.W); b.y = keep(b.y, b.t, b.h, st.H);
    document.documentElement.style.setProperty('transform', 'translate(' + (b.l * z + b.x) + 'px,' + (b.t * z + b.y) + 'px) scale(' + b.k * z + ')', 'important');
    return z;
  }
  function hrefOf(e){
    if (typeof e.href === 'string') return e.href;
    try { return new URL(e.getAttribute('href') || e.getAttribute('xlink:href'), document.baseURI).href; } catch (x) { return ''; }
  }
  // ---- the keyboard: the links and highlights on screen, in reading order ----
  // number i of them (-1: the last), or null: [i, is it a highlight, its address or id, boxes: left, top, right, bottom, ...]
  function stop(i){
    var all = [], id = {};
    function add(mark, what, rects){
      var b = [], k, r;
      for (k = 0; k < rects.length; k++) {
        r = rects[k];
        if (r.width > 1 && r.height > 1 && r.left + r.width / 2 > 0 && r.left + r.width / 2 < st.W && r.top + r.height / 2 > 0 && r.top + r.height / 2 < st.H) b.push(r.left, r.top, r.right, r.bottom);
      }
      if (!b.length) return;
      if (mark && id[what]) { id[what].b = id[what].b.concat(b); return; }
      var col = Math.floor(b[0] / (st.W / st.cols)), v = {m: mark, w: what, b: b, c: st.rtl ? -col : col, n: all.length};
      if (mark) id[what] = v;
      all.push(v);
    }
    var q = document.querySelectorAll('a');
    for (var j = 0; j < q.length; j++) if (q[j].getAttribute('href') || q[j].getAttribute('xlink:href')) add(0, hrefOf(q[j]), q[j].getClientRects());
    for (j = 0; j < hls.length; j++) add(1, hls[j][0], hls[j][1].getClientRects());
    all.sort(function(a, b){ return a.c - b.c || (Math.abs(a.b[1] - b.b[1]) > 4 ? a.b[1] - b.b[1] : st.rtl ? b.b[0] - a.b[0] : a.b[0] - b.b[0]) || a.n - b.n; });
    if (i < 0) i = all.length - 1;
    return all[i] ? [i, all[i].m, all[i].w].concat(all[i].b) : null;
  }
  function linkAt(x, y){
    var e = document.elementFromPoint(x, y);
    while (e && !(e.tagName && e.tagName.toLowerCase() === 'a' && (e.getAttribute('href') || e.getAttribute('xlink:href')))) e = e.parentElement;
    if (!e) {
      // the button of a footnote is small, so a tap close by counts too
      var f = document.querySelectorAll('a.fn'), best = 16;
      for (var i = 0; i < f.length; i++) {
        var r = f[i].getClientRects()[0];
        if (!r) continue;
        var d = Math.hypot(Math.max(r.left - x, x - r.right, 0), Math.max(r.top - y, y - r.bottom, 0));
        if (d < best) { best = d; e = f[i]; }
      }
    }
    return e ? hrefOf(e) : '';
  }
  // ---- search: the same folding as Find.kt, so "the 3rd match in this chapter" is the same one ----
  var FOLD = {};
  var HL = !!(window.Highlight && window.CSS && CSS.highlights);
  function fold(ch){
    var f = FOLD[ch];
    if (f === undefined) {
      f = ch.normalize('NFKD').replace(/[\p{Mn}\p{Cf}\u0640]/gu, '').toLowerCase()
        .replace(/\u0671/g, '\u0627').replace(/[\u0649\u06CC]/g, '\u064A').replace(/\u0629/g, '\u0647')
        .replace(/\u06A9/g, '\u0643').replace(/[\u2018\u2019\u02BC]/g, "'").replace(/[\u201C\u201D]/g, '"');
      FOLD[ch] = f;
    }
    return f;
  }
  // the chapter's text, folded, with the text node and offset each folded character came from
  function index(){
    var root = document.body || document.documentElement;
    var w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, {acceptNode: function(n){
      for (var p = n.parentNode; p && p !== root; p = p.parentNode) {
        var t = (p.localName || '').toLowerCase();
        if (t === 'style' || t === 'script' || t === 'noscript' || t === 'head') return NodeFilter.FILTER_REJECT;
      }
      return NodeFilter.FILTER_ACCEPT;
    }});
    var text = [], nodes = [], offs = [], space = true, n;
    while ((n = w.nextNode())) {
      var s = n.data;
      for (var i = 0; i < s.length; ) {
        var cp = s.codePointAt(i), k = cp > 0xFFFF ? 2 : 1, ch = s.substr(i, k), f;
        if (cp >= 65 && cp <= 90) f = String.fromCharCode(cp + 32); else if (cp < 128) f = ch; else f = fold(ch);
        for (var j = 0; j < f.length; j++) {
          var c = f.charAt(j);
          if (/\s/.test(c)) { if (space) continue; space = true; c = ' '; } else space = false;
          text.push(c); nodes.push(n); offs.push(i);
        }
        i += k;
      }
    }
    return {text: text.join(''), nodes: nodes, offs: offs};
  }
  // Mark every match of q (already folded). nth >= 0: also mark that one strongly and return its
  // page (scroll mode: scroll to it, return 0); -1 when there is nothing to show.
  function mark(q, nth, of, pos){
    if (HL) { CSS.highlights.delete('folio-hits'); if (nth >= 0) CSS.highlights.delete('folio-hit'); }
    if (!q) return -1;
    var ix = index(), at = [], i = 0;
    while ((i = ix.text.indexOf(q, i)) >= 0) { at.push(i); i += q.length; }
    if (!at.length) return -1;
    function range(a){
      var r = document.createRange(), b = a + q.length - 1, nb = ix.nodes[b], ob = ix.offs[b], d = nb.data;
      var e = ob + (d.codePointAt(ob) > 0xFFFF ? 2 : 1);
      // take the vowel marks on the last letter too
      while (e < d.length && /[\p{Mn}\p{Cf}\u0640]/u.test(d.charAt(e))) e++;
      r.setStart(ix.nodes[a], ix.offs[a]);
      r.setEnd(nb, e);
      return r;
    }
    if (HL) {
      var all = new Highlight();
      for (var k = 0; k < at.length; k++) all.add(range(at[k]));
      CSS.highlights.set('folio-hits', all);
    }
    if (nth < 0) return -1;
    var pick = Math.min(nth, at.length - 1);
    if (at.length !== of) {
      // the file and the page count differently: take the match nearest the same spot
      var best = 2;
      for (var m = 0; m < at.length; m++) { var d = Math.abs(at[m] / ix.text.length - pos); if (d < best) { best = d; pick = m; } }
    }
    var r = range(at[pick]);
    if (HL) { var one = new Highlight(r); one.priority = 1; CSS.highlights.set('folio-hit', one); }
    var rs = r.getClientRects(), b = rs.length ? rs[0] : r.getBoundingClientRect();
    if (st.scroll) { window.scrollTo(0, Math.max(0, b.top + window.scrollY - st.H / 3)); return 0; }
    var x = b.left + b.width / 2 + scroller().scrollLeft;
    return st.rtl ? Math.floor((st.W - 1 - x) / st.W) : Math.floor(x / st.W);
  }
  function unmark(){ if (HL) { CSS.highlights.delete('folio-hits'); CSS.highlights.delete('folio-hit'); } return 1; }
  // ---- picking text: press and hold on a word, slide to pick more, drag a handle to change it ----
  // pk.a: the part that stays picked (the first word, or the far end while a handle moves);
  // pk.r: what is picked now. Drawn as a CSS highlight, so Chrome's own selection menu never shows.
  var pk = null;
  var SEG = (window.Intl && Intl.Segmenter) ? new Intl.Segmenter(undefined, {granularity: 'word'}) : null;
  var WORD = /[\p{L}\p{M}\p{N}_\u0640\u2019']/u;
  function caretAt(x, y){
    var r = document.caretRangeFromPoint ? document.caretRangeFromPoint(x, y) : null;
    return r && r.startContainer.nodeType === 3 ? r : null;
  }
  // the word under (x, y); strict: the point must be on the word itself, not in the margin by it
  function wordAt(x, y, strict){
    var c = caretAt(x, y);
    if (!c) return null;
    var n = c.startContainer, s = n.data, o = c.startOffset, a, b;
    if (!s.length) return null;
    if (SEG) {
      var it = SEG.segment(s), g = it.containing(Math.min(o, s.length - 1));
      if ((!g || !g.isWordLike) && o > 0) { var g2 = it.containing(o - 1); if (g2 && g2.isWordLike) g = g2; }
      if (!g || !g.isWordLike) return null;
      a = g.index; b = g.index + g.segment.length;
    } else {
      a = o; b = o;
      while (a > 0 && WORD.test(s.charAt(a - 1))) a--;
      while (b < s.length && WORD.test(s.charAt(b))) b++;
      if (a === b) return null;
    }
    var r = document.createRange();
    r.setStart(n, a); r.setEnd(n, b);
    if (strict) {
      var rs = r.getClientRects(), hit = false;
      for (var i = 0; i < rs.length && !hit; i++) {
        var q = rs[i];
        hit = x >= q.left - 8 && x <= q.right + 8 && y >= q.top - 8 && y <= q.bottom + 8;
      }
      if (!hit) return null;
    }
    return r;
  }
  function pickShow(){ if (HL) CSS.highlights.set('folio-pick', new Highlight(pk.r)); return 1; }
  function pickClear(){ pk = null; if (HL) CSS.highlights.delete('folio-pick'); return 1; }
  function pickStart(x, y){
    pickClear();
    if (!HL) return 0;
    var w = wordAt(x, y, true);
    if (!w) return 0;
    pk = {a: w, r: w.cloneRange()};
    return pickShow();
  }
  // all the words on screen
  function pickAll(){
    pickClear();
    if (!HL) return 0;
    var w = where(-1), q = w.slice(-2);
    if (w[0] < 0 || q[1] < q[0]) return 0;
    // a space at the end of the last line has its place on the next page
    for (var h; q[1] > q[0] && (h = textAt(q[1])) && !/\S/.test(tx.n[h[0]].data.charAt(h[1])); ) q[1]--;
    var r = rangeOf(q[0], q[1] + 1);
    pk = {a: r, r: r.cloneRange()};
    return pickShow();
  }
  function pickTo(x, y){
    if (!pk) return 0;
    var w = wordAt(x, y, false) || caretAt(x, y);
    if (!w) return 0;
    var a = pk.a, r = document.createRange();
    if (w.compareBoundaryPoints(Range.START_TO_START, a) < 0) r.setStart(w.startContainer, w.startOffset); else r.setStart(a.startContainer, a.startOffset);
    if (w.compareBoundaryPoints(Range.END_TO_END, a) > 0) r.setEnd(w.endContainer, w.endOffset); else r.setEnd(a.endContainer, a.endOffset);
    if (r.collapsed) return 0;
    pk.r = r;
    return pickShow();
  }
  // a handle is being dragged (-1 the start one, 1 the end one): the other end stays put
  function pickHandle(which){
    if (!pk) return 0;
    var a = pk.r.cloneRange();
    a.collapse(which > 0);
    pk.a = a;
    return 1;
  }
  function blockOf(n){
    for (var p = n.parentNode; p && p.nodeType === 1; p = p.parentNode) {
      var d = getComputedStyle(p).display;
      if (d.indexOf('inline') !== 0 && d !== 'contents' && d.indexOf('ruby') !== 0) return p;
    }
    return null;
  }
  // the picked words as text, with a line break between paragraphs (like a copied selection)
  function textOf(r){
    var root = r.commonAncestorContainer;
    if (root.nodeType === 3) return r.toString().replace(/\s+/g, ' ').trim();
    var w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT | NodeFilter.SHOW_ELEMENT), out = '', last = null, n;
    while ((n = w.nextNode())) {
      if (!r.intersectsNode(n)) continue;
      if (n.nodeType === 1) {
        var t = (n.localName || '').toLowerCase();
        if (t === 'br') out += '\n';
        continue;
      }
      var skip = false;
      for (var p = n.parentNode; p && p !== root; p = p.parentNode) {
        var tn = (p.localName || '').toLowerCase();
        if (tn === 'style' || tn === 'script' || tn === 'rt' || tn === 'rp') { skip = true; break; }
      }
      if (skip) continue;
      var s = n.data;
      if (n === r.endContainer) s = s.substring(0, r.endOffset);
      if (n === r.startContainer) s = s.substring(r.startOffset);
      s = s.replace(/\s+/g, ' ');
      var bl = blockOf(n);
      if (last !== null && bl !== last) out += '\n';
      last = bl;
      out += s;
    }
    return out.replace(/ *\n[ \n]*/g, '\n').replace(/ {2,}/g, ' ').trim();
  }
  // the box of one letter at a picked end, or the caret there
  function edgeBox(node, off, atEnd){
    var r = document.createRange();
    if (node.nodeType === 3 && node.data.length) {
      var i = atEnd ? Math.max(0, off - 1) : Math.min(off, node.data.length - 1);
      r.setStart(node, i); r.setEnd(node, Math.min(node.data.length, i + 1));
    } else { r.setStart(node, off); r.collapse(true); }
    var rs = r.getClientRects();
    return rs.length ? rs[atEnd ? rs.length - 1 : 0] : r.getBoundingClientRect();
  }
  function rtlAt(node){
    var e = node.nodeType === 1 ? node : node.parentElement;
    return !!e && getComputedStyle(e).direction === 'rtl';
  }
  // [text, start handle x / top / bottom, end handle x / top / bottom, rtl start, rtl end]
  function pickInfo(){
    if (!pk) return null;
    var r = pk.r, s = edgeBox(r.startContainer, r.startOffset, false), e = edgeBox(r.endContainer, r.endOffset, true);
    var rs = rtlAt(r.startContainer), re = rtlAt(r.endContainer);
    return [textOf(r), rs ? s.right : s.left, s.top, s.bottom, re ? e.left : e.right, e.top, e.bottom];
  }
  // ---- the pictures of a PDF are drawn from its pages, which takes a while: the words come first,
  // then the pictures one by one, those nearest to the screen before the others ----
  var busy = 0;
  function pics(){
    while (busy < 2) {
      var l = document.querySelectorAll('image[data-h]'), best = null, near = 0;
      for (var i = 0; i < l.length; i++) {
        var r = l[i].getBoundingClientRect();
        var d = st.scroll ? Math.abs(r.top + r.height / 2 - st.H / 2) : Math.abs(r.left + r.width / 2 - st.W / 2);
        if (!best || d < near) { best = l[i]; near = d; }
      }
      if (!best) break;
      busy++;
      best.onload = best.onerror = function(){ this.onload = this.onerror = null; busy--; pics(); };
      best.setAttribute('href', best.getAttribute('data-h'));
      best.removeAttribute('data-h');
    }
    return 1;
  }
  return {anchors: anchors, zoomBy: zoomBy, where: where, pics: pics, pageOf: pageOf, seek: seek, notes: notes, noteAt: noteAt, markSrc: markSrc, pickSrc: pickSrc, words: words,
    apply: apply, info: info, go: go, fresh: fresh, scrollFrac: scrollFrac, anchorPage: anchorPage, linkAt: linkAt, mark: mark, unmark: unmark,
    hold: hold, stop: stop, pickAll: pickAll, pickStart: pickStart, pickTo: pickTo, pickHandle: pickHandle, pickInfo: pickInfo, pickClear: pickClear};
})();
"""
    }

    var listener: Listener? = null
    var menuOpen = false
        set(v) { field = v; invalidate() }
    val cfg = Config()

    private val web = WebView(context)
    private val overlay = TurnOverlay(context)
    private var book: FlowSource? = null

    /**
     * The first word on the screen the reader last turned, scrolled or jumped to: how many
     * characters into the chapter's text it is, or -1 when that screen has no words. Changes of
     * layout (folding, turning the phone, text size) go to the page that holds it and leave it as
     * it is, so however often they happen the reader is never carried away from that sentence.
     */
    var place = -1
        private set
    private var seen: Seen? = null
    /** Where in the chapter's text the entries of the contents begin, once the page has said. */
    private var starts: List<Int>? = null
    /** The first and last character on screen, or -1. */
    private var span = -1 to -1
    /** The entry of the contents being read. */
    var entry: EpubBook.TocEntry? = null
        private set
    private fun findEntry() { entry = if (chapter < 0) null else book?.entryAt(chapter, starts, span.first, span.second) }
    /** What draws the pages is gone (see [Listener.onGone]). */
    private var gone = false
    /** Where the bookmarks on screen go: x, top, bottom of their first word (view px), and whether it reads right to left. */
    private var ribbons: List<FloatArray> = emptyList()
    private var notesJs: String? = null
    var footer: Footer? = null
        set(v) { field = v; invalidate() }

    var chapter = -1
        private set
    var page = 0
        private set
    var pages = 1
        private set
    private var ready = false
    private var loaded = false
    /** Mode the current layout was built with (cfg.scroll may already have changed). */
    private var layoutScroll = false
    private var loadGen = 0
    private var lenient = false
    /** Counts the loads, and is part of the address of a page of fixed layout: only one of another address starts at its natural scale again. */
    private var loads = 0
    /** The size of [web] when the chapter was asked for. */
    private var loadW = 0
    private var loadH = 0
    private var target: Target? = null
    /** The target being gone to right now. */
    private var landing: Target? = null
    private var twoUp = false
    private var cssScale = 1f       // view px per CSS px
    private var docHeightCss = 0f
    /**
     * The chapter is loading or not at its place yet: plain paper is drawn over it, so neither a
     * white page nor another place shows first. With [coveredAt], to say so when it takes long.
     */
    private var covered = true
    private var coveredAt = 0L
    private var lastFoot: Pair<String, String>? = null
    private var linkReturn: Triple<Int, Float, Int>? = null
    /** Words search is showing (folded with [Find]): marked in every chapter opened. */
    private var findKey: String? = null

    // turn state
    private var turnDir = 0
    private var animDone = false
    private var webSettled = false
    private var queued = 0
    private var vsId = 0L

    // insets
    private var insetL = 0
    private var insetT = 0
    private var insetR = 0
    private var insetB = 0

    // touch
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var velocity: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var dragMode = 0         // 0 undecided, 1 page turn, 2 vertical scroll, 3 ignored, 4 two fingers on a fixed page, 5 moving a zoomed one
    private var overPull = 0f
    private var pullFromEnd = false
    private var pullFromStart = false
    private var scrollRemainder = 0f
    private val scroller = OverScroller(context)

    // picking text
    /** Something is picked: drawn by the page itself, with two handles drawn here. */
    private var picked = false
    /** The finger is down and moving one end of the picked text. */
    private var picking = false
    /** This touch became a pick (or cleared one): it is not a tap, a turn or a scroll. */
    private var pickGesture = false
    private var pickBusy = false
    private var pickPending: PointF? = null
    private var pickGen = 0
    /** This touch is a mouse's: dragging over words or a double click picks them. */
    private var mouse = false
    private var mouseTried = false
    private var doubleClick = false
    /** The click only put picked words down. */
    private var putDown = false
    private val wheel = WheelSteps()
    /** When the wheel last moved the page: a chapter's end stops it for a moment. */
    private var wheelMovedAt = 0L
    private var lastX = 0f
    /** Handle positions in view px: x, top, bottom of the start one, then of the end one. */
    private val handles = FloatArray(6)
    private var loupe: Magnifier? = null
    private val holdTask = Runnable { beginPick() }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3C7FD9.toInt() }

    private val footPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.SERIF }
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ribbonPath = android.graphics.Path()
    /** Where a tap on the footer's icon and on its words counts (empty while they aren't drawn). */
    private val footerIcon = RectF()
    private val footerTouch = RectF()
    private val spinePaint = Paint()
    private val coverPaint = Paint()
    private var texturePaint: Paint? = null
    private val dens get() = resources.displayMetrics.density
    private fun dp(v: Float) = v * dens

    init {
        setWillNotDraw(false)
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.isFocusable = false
        web.isFocusableInTouchMode = false
        web.isLongClickable = false
        web.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = false
            loadWithOverviewMode = false
            defaultTextEncodingName = "utf-8"
            mediaPlaybackRequiresUserGesture = true
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = serve(request.url)
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                post { openLink(request.url.toString()) }
                return true
            }
            override fun onPageFinished(view: WebView, url: String) {
                onLoaded(url)
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) = lost()
        }
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        web.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (book != null && chapter >= 0 && loaded && !sizeLaid()) relayoutSoon()
        }
        overlay.visibility = View.INVISIBLE
        addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        placeChildren()
    }

    // =====================================================================
    // Public API
    // =====================================================================

    /** [place]: the word to come back to in [chapter], or -1 to go [frac] of the way through it. */
    fun open(b: FlowSource, chapter: Int, frac: Float, place: Int = -1) {
        begin(b)
        load(chapter.coerceIn(0, b.spine.size - 1), if (place >= 0) Target.Place(place, frac) else Target.Frac(frac))
    }

    /** Open [b], the text of a PDF, at character [ch] of its page [page], which is in [chapter]. */
    fun openAt(b: FlowSource, chapter: Int, page: Int, ch: Int) {
        begin(b)
        load(chapter.coerceIn(0, b.spine.size - 1), Target.Source(page, ch))
    }

    private fun begin(b: FlowSource) {
        book = b
        web.setBackgroundColor(cfg.paper)
        texturePaint = if (cfg.texture) makeTexture() else null
    }

    /** Chapter and how far into it the current screen starts, for saving the reading spot. */
    fun position(): Pair<Int, Float> = chapter.coerceAtLeast(0) to startFrac()

    fun goTo(ch: Int, frac: Float) {
        val b = book ?: return
        clearPick()
        abortTurn()
        load(ch.coerceIn(0, b.spine.size - 1), Target.Frac(frac))
    }

    /**
     * Go to character [ch] of the PDF's page [page], in [ch0] of its text. With [end], mark the
     * characters up to there as the place search found, and other places with [key].
     */
    fun goToSource(ch0: Int, page: Int, ch: Int, end: Int = -1, key: String? = null) {
        val b = book ?: return
        clearPick()
        abortTurn()
        if (key != null) findKey = key
        val t = Target.Source(page, ch, end)
        if (ch0 == chapter && ready && loaded) {
            if (key != null) ask("__folio.mark(" + JSONObject.quote(key) + ",-1,0,0)", null)
            jump(t)
        } else load(ch0.coerceIn(0, b.spine.size - 1), t)
    }

    /** Go to screen [p] of chapter [ch] (scrolling: that many screens down it). */
    fun goToPage(ch: Int, p: Int, of: Int) {
        val b = book ?: return
        clearPick()
        abortTurn()
        if (ch == chapter && ready && loaded && !cfg.scroll) goPage(p, moved = true) { report() }
        else load(ch.coerceIn(0, b.spine.size - 1), Target.Frac((p + 0.01f) / of.coerceAtLeast(1)))
    }

    /**
     * Highlights and bookmarks to show in a PDF's text. [marks]: id, colour, page, from, to;
     * [pages]: page, character (-1 for a bookmark on the page as a whole).
     */
    fun setNotes(marks: List<Array<Any>>, pages: List<IntArray>) {
        notesJs = "__folio.notes(" + JSONArray(marks.map { JSONArray(it) }) + "," + JSONArray(pages.map { JSONArray(it) }) + ")"
        if (loaded && ready) ask(notesJs + ";__folio.where($place)") { see(it); report() }
    }

    /** Where the picked words are in the PDF: page, from, to for each page they touch. */
    fun pickSource(cb: (List<IntArray>) -> Unit) {
        if (!picked) { cb(emptyList()); return }
        ask("__folio.pickSrc()") { r ->
            val a = try { JSONArray(r) } catch (e: Exception) { JSONArray() }
            cb((0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { q -> IntArray(3) { q.optInt(it) } } })
        }
    }

    /** The first words on screen, at most about [n] letters. */
    fun firstWords(n: Int, cb: (String) -> Unit) {
        if (!loaded || place < 0) { cb(""); return }
        ask("__folio.words($place,$n)") { r ->
            cb(try { JSONTokener(r ?: "null").nextValue() as? String } catch (e: Exception) { null } ?: "")
        }
    }

    fun goToEntry(entry: EpubBook.TocEntry) {
        val b = book as? EpubBook ?: return
        clearPick()
        val e = if (b.spineIndexOf(entry.path) >= 0) entry else b.reachable(entry) ?: return
        val i = b.spineIndexOf(e.path)
        if (i < 0) return
        abortTurn()
        if (i == chapter && ready && e.anchor != null) jump(Target.Anchor(e.anchor)) else load(i, e.anchor?.let { Target.Anchor(it) } ?: Target.Start)
    }

    /** Go to a place search found ([key] folded): the [nth] of [of] matches in chapter [ch], [pos] through it. */
    fun showFind(key: String, ch: Int, nth: Int, of: Int, pos: Float) {
        val b = book ?: return
        clearPick()
        findKey = key
        abortTurn()
        val t = Target.Find(nth, of, pos)
        if (ch == chapter && ready && loaded) jump(t) else load(ch.coerceIn(0, b.spine.size - 1), t)
    }

    /** Take the search marks off. */
    fun clearFind() {
        findKey = null
        if (loaded) ask("window.__folio && __folio.unmark()", null)
    }

    /** Drop the picked text. [notify] tells the listener (to hide its actions). */
    fun clearPick(notify: Boolean = true) {
        removeCallbacks(holdTask)
        dropMark()
        val had = picked || picking
        pickGen++
        picked = false; picking = false; pickBusy = false; pickPending = null
        hideLoupe()
        if (!had) return
        if (loaded) ask("window.__folio && __folio.pickClear()", null)
        invalidate()
        if (notify) listener?.onPick(null, null)
    }

    fun hasPick() = picked || picking

    /** Picks all the words on screen. */
    fun pickScreen() {
        if (!isReady || menuOpen || turnDir != 0) return
        clearPick()
        dropMark()
        mouse = true
        askPick("__folio.pickAll()") {}
    }

    /** The word under a right click, without a drag to follow. */
    private fun pickAt(x: Float, y: Float, missed: () -> Unit) = askPick("__folio.pickStart(${cssX(x)},${cssY(y)})", missed)

    private fun askPick(js: String, missed: () -> Unit) {
        val g = ++pickGen
        pickBusy = true
        ask(js) { r ->
            if (g != pickGen) return@ask
            pickBusy = false
            if (r != "1") { missed(); return@ask }
            picked = true
            finishPick()
        }
    }

    /** A right click: the actions for the highlight or the word under it, and elsewhere the menu. */
    private fun rightClick(x: Float, y: Float) {
        if (menuOpen) { listener?.onMenuTap(); return }
        if (!isReady || turnDir != 0 || book == null) return
        clearPick()
        dropMark()
        mouse = true
        val word = { pickAt(x, y) { listener?.onMenuTap() } }
        if (notesJs != null) markOr(cssX(x), cssY(y), word) else word()
    }

    // ---- the keyboard: from one link or highlight to the next ----

    /** The one it is on: its number among those on screen, whether it is a highlight, and its address or id. */
    private var markAt = -1
    private var markIsNote = false
    private var markWhat = ""
    private val markBoxes = ArrayList<RectF>()
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var markGen = 0

    /** Draws a line around the next (1) link or highlight on screen, or the one before (-1); [none] runs when there is none. */
    fun nextMark(d: Int, none: () -> Unit) {
        if (!isReady || menuOpen || markAt == 0 && d < 0) { dropMark(); none(); return }
        val i = if (markAt >= 0) markAt + d else if (d > 0) 0 else -1
        val g = ++markGen
        ask("__folio.stop($i)") { r ->
            if (g != markGen) return@ask
            val a = try { JSONArray(r) } catch (e: Exception) { null }
            dropMark()
            if (a == null || a.length() < 7) { none(); return@ask }
            markAt = a.optInt(0)
            markIsNote = a.optInt(1) == 1
            markWhat = a.optString(2)
            for (k in 3 until a.length() - 3 step 4) {
                fun v(n: Int) = a.optDouble(k + n, 0.0).toFloat() * cssScale
                markBoxes += RectF(v(0) + web.left, v(1) + web.top, v(2) + web.left, v(3) + web.top)
            }
            invalidate()
        }
    }

    /** Follows the link, or opens the highlight, the keyboard is on. */
    fun openMark(): Boolean {
        if (markAt < 0) return false
        val box = RectF(markBoxes[0]).also { b -> markBoxes.forEach { b.union(it) } }
        val what = markWhat
        val note = markIsNote
        dropMark()
        if (note) listener?.onMarkTap(what, box) else openLink(what)
        return true
    }

    private fun dropMark() {
        markGen++
        if (markAt < 0) return
        markAt = -1
        markBoxes.clear()
        invalidate()
    }

    /** Ctrl with + and -, for a book of fixed layout, whose text has no other size: false for any other book. */
    fun zoomStep(d: Int): Boolean {
        if (!fixed) return false
        val f = when { d > 0 -> ZOOM_STEP; d < 0 -> 1 / ZOOM_STEP; else -> 1 / size }
        dropMark()
        zoomBy(f, web.left + web.width / 2f, web.top + web.height / 2f, 0f, 0f)
        return true
    }

    /** A chapter is on screen, so [position] and [place] mean something. */
    val isReady get() = ready && landing == null

    fun canReturnFromLink() = linkReturn != null

    fun returnFromLink() {
        val r = linkReturn ?: return
        linkReturn = null
        clearPick()
        abortTurn()
        load(r.first, if (r.third >= 0) Target.Place(r.third, r.second) else Target.Frac(r.second))
    }

    /** Re-run layout after a setting changed, keeping the reading position. */
    fun relayout() {
        if (book == null || chapter < 0 || gone) return
        web.setBackgroundColor(cfg.paper)
        web.settings.textZoom = cfg.zoom
        texturePaint = if (cfg.texture) makeTexture() else null
        computeTwoUp()
        invalidate()
        if (!loaded) return // the chapter being loaded will pick the new settings up itself
        clearPick()
        abortTurn()
        // keep a pending target (an earlier relayout or a link may not have landed yet)
        if (target == null) target = landing ?: here(startFrac())
        removeCallbacks(scrollReport)
        ready = false
        setup()
        invalidate()
    }

    fun setSafeInsets(l: Int, t: Int, r: Int, b: Int) {
        if (l == insetL && t == insetT && r == insetR && b == insetB) return
        insetL = l; insetT = t; insetR = r; insetB = b
        placeChildren()
    }

    fun next() = step(1)
    fun prev() = step(-1)

    fun onPause() { if (!gone) web.onPause() }
    fun onResume() { if (!gone) web.onResume() }

    /** Runs [js] in the page. Once the view is let go of there is no page to ask, and an answer still on its way is dropped. */
    private fun ask(js: String, then: ((String?) -> Unit)? = null) {
        if (gone) return
        web.evaluateJavascript(js, then?.let { t -> ValueCallback<String> { if (!gone) t(it) } })
    }

    /** Calls [then] when the page as it is now has been drawn; not once the view is let go of. */
    private fun drawn(then: () -> Unit) {
        if (gone) return
        web.postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) { if (!gone) then() }
        })
    }

    /** Nothing that was begun goes on from here: the page is gone, or about to be. */
    private fun halt() {
        ready = false
        loaded = false
        covered = true
        coveredAt = 0L
        loadGen++
        picked = false; picking = false; pickGen++
        removeCallbacks(holdTask); removeCallbacks(relayoutTask); removeCallbacks(scrollReport)
    }

    fun release() {
        halt()
        hideLoupe()
        overlay.cancelAnim()
        if (!gone) web.stopLoading()
        web.webViewClient = WebViewClient()
        removeView(web)
        stopCounting()
        gone = true
        web.destroy()
        book = null
    }

    /**
     * What draws the pages has ended. Folio would be closed too if this weren't answered with true.
     * Called for each of the two pages; the listener hears of it once.
     */
    private fun lost(): Boolean {
        if (gone) return true
        gone = true
        halt()
        abortTurn()
        // not from inside the page's own call: the listener takes this view away
        post { if (book != null) listener?.onGone() }
        return true
    }

    // =====================================================================
    // Loading and layout
    // =====================================================================

    private fun placeChildren() {
        val footer = (dp(26f) + insetB).roundToInt()
        for (v in listOfNotNull(web, overlay, counter)) {
            val lp = v.layoutParams as LayoutParams
            lp.setMargins(insetL, insetT + dp(6f).roundToInt(), insetR, footer)
            v.layoutParams = lp
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (book != null && chapter >= 0) {
            // paper over the pages until they fit the new size: what they show until then is of no use
            if (loaded && !cfg.scroll && oldw > 0 && turnDir == 0) {
                if (!covered) coveredAt = SystemClock.uptimeMillis()
                covered = true
                resized = true
                postInvalidateDelayed(SLOW + 20)
            }
            relayoutSoon()
        }
    }

    /** The screen changed its size and the pages haven't been drawn for the new one yet. */
    private var resized = false
    /** The size, in CSS pixels, the chapter was last laid out for. */
    private var laidW = -1
    private var laidH = -1

    private fun relayoutSoon() {
        // let the WebView take its new size first, then re-paginate
        removeCallbacks(relayoutTask)
        postDelayed(relayoutTask, 120)
    }

    /** The page's own size can change without this view's, or later: the camera's cutout is somewhere else after a fold. */
    private fun sizeLaid() = laidW == floor(web.width / dens).toInt().coerceAtLeast(1) && laidH == floor(web.height / dens).toInt().coerceAtLeast(1)

    /** Looks once more, a while after the layout, whether the right page is on screen. */
    private fun holdPage(g: Int) {
        if (g != loadGen || !ready || turnDir != 0 || cfg.scroll) return
        ask("__folio.hold($page)") { r -> if (r == "1" && g == loadGen) { ask("__folio.fresh()", null); report() } }
    }

    private val relayoutTask = Runnable { relayout() }

    private fun computeTwoUp() {
        val w = width - insetL - insetR
        val h = height
        twoUp = !cfg.scroll && book?.fixedLayout != true && when (cfg.pagesSetting) {
            1 -> false
            2 -> true
            else -> w / dens >= 580f && w > h * 0.7f
        }
    }

    private fun urlFor(path: String) =
        "https://$HOST/" + path.split('/').joinToString("/") { Uri.encode(it) } +
            (if (fixed) "?n=$loads" else "") + if (lenient) (if (fixed) "&" else "?") + "lenient=1" else ""

    private fun load(index: Int, t: Target) {
        val b = book ?: return
        if (gone) return
        clearPick()
        loadGen++
        chapter = index
        target = t
        landing = null
        ready = false
        loaded = false
        lenient = false
        loads++
        loadW = web.width
        loadH = web.height
        page = 0
        pages = 1
        place = -1
        seen = null
        starts = null
        span = -1 to -1
        findEntry()
        size = 1f
        ribbons = emptyList()
        if (!covered || coveredAt == 0L) coveredAt = SystemClock.uptimeMillis()
        covered = true
        postInvalidateDelayed(SLOW + 20)
        computeTwoUp()
        web.settings.textZoom = cfg.zoom
        web.loadUrl(urlFor(b.spine[index].path))
        invalidate()
    }

    private fun serve(url: Uri): WebResourceResponse? {
        val b = book
        if (url.host != HOST || b == null) return WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, ByteArrayInputStream(ByteArray(0)))
        val path = EpubBook.normalize(url.path ?: "")
        if (b.spineIndexOf(path) >= 0) {
            // A chapter: read it whole, so that one missing or damaged in the file shows a few
            // words saying so (and the reader can turn on to the next) instead of an empty page.
            val bytes = try { b.chapterBytes(path) } catch (e: Exception) { null }
                ?: return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(brokenChapter()))
            var type = b.mediaType(path)
            if (url.getQueryParameter("lenient") != null || type == "application/octet-stream") type = "text/html"
            return WebResourceResponse(type, "utf-8", ByteArrayInputStream(bytes))
        }
        val stream = try { b.open(path) } catch (e: Exception) { null }
            ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, ByteArrayInputStream(ByteArray(0)))
        var type = b.mediaType(path)
        if (url.getQueryParameter("lenient") != null || type == "application/octet-stream" && path.endsWith("htm", true)) type = "text/html"
        if (type.endsWith("javascript")) return WebResourceResponse("text/javascript", "utf-8", ByteArrayInputStream(ByteArray(0)))
        return WebResourceResponse(type, if (type.startsWith("text/") || type.contains("xml")) "utf-8" else null, stream)
    }

    /** The page shown in place of a chapter that can't be read from the book's file. */
    private fun brokenChapter(): ByteArray {
        val t = TextUtils.htmlEncode(context.getString(R.string.chapter_broken))
        val m = TextUtils.htmlEncode(context.getString(R.string.chapter_broken_body))
        return ("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>$t</title></head>" +
            "<body dir=\"auto\"><div style=\"margin-top:30vh;text-align:center\"><h2>$t</h2><p>$m</p></div></body></html>").toByteArray()
    }

    private fun onLoaded(url: String) {
        val b = book ?: return
        val u = Uri.parse(url)
        if (u.host != HOST || chapter !in b.spine.indices) return
        if (EpubBook.normalize(u.path ?: "") != b.spine[chapter].path) return
        loaded = true
        setup()
    }

    private fun css(c: Int) = String.format("#%06X", c and 0xFFFFFF)

    private fun cfgJson(): String = JSONObject().apply {
        // one CSS px = `density` view px in this WebView (no page zoom)
        cssScale = dens
        put("W", floor(web.width / dens).toInt().coerceAtLeast(1))
        put("H", floor(web.height / dens).toInt().coerceAtLeast(1))
        put("cols", if (twoUp) 2 else 1)
        put("scroll", cfg.scroll)
        put("fxl", book?.fixedLayout == true)
        put("paper", css(cfg.paper))
        put("ink", css(cfg.ink))
        put("link", css(cfg.link))
        put("line", css(blendHex(cfg.paper, cfg.ink, 0.25f)))
        put("font", when (cfg.font) { 1 -> "'Noto Serif', Georgia, serif"; 2 -> "Roboto, 'Noto Sans', sans-serif"; else -> "" })
        put("lh", when (cfg.spacing) { 0 -> "1.35"; 2 -> "1.85"; else -> "1.6" })
        put("mx", intArrayOf(16, 28, 46)[cfg.margins.coerceIn(0, 2)])
        put("mt", 18)
        put("mb", 10)
        put("gray", cfg.grayscale)
        put("dim", cfg.dark)
        // places search found: amber marker, stronger for the one being looked at
        put("hits", if (cfg.dark) "rgba(255,190,60,.26)" else "rgba(255,176,0,.28)")
        put("hit", if (cfg.dark) "rgba(255,190,60,.55)" else "rgba(255,176,0,.62)")
        // picked text: the same blue as picked text in PDFs
        put("pick", if (cfg.dark) "rgba(127,176,240,.38)" else "rgba(127,176,240,.5)")
        if (cfg.marks.isNotEmpty()) put("marks", JSONArray(cfg.marks.map {
            "rgba(${Color.red(it)},${Color.green(it)},${Color.blue(it)},${if (cfg.dark) ".34" else ".55"})"
        }))
    }.toString()

    private fun blendHex(a: Int, b: Int, k: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * k).roundToInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * k).roundToInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).roundToInt(),
    )

    private fun setup() {
        // A page of fixed layout is wider than the screen, and the WebView enlarges it along with the
        // screen by itself. Nothing but loading it anew takes that back.
        if (fixed && (web.width != loadW || web.height != loadH)) { load(chapter, target ?: Target.Start); return }
        val g = loadGen
        layoutScroll = cfg.scroll
        laidW = floor(web.width / dens).toInt().coerceAtLeast(1)
        laidH = floor(web.height / dens).toInt().coerceAtLeast(1)
        // with a search open, mark its words in this chapter too (a Find target marks them itself)
        val mark = findKey?.takeIf { target !is Target.Find }?.let { "\n__folio.mark(" + JSONObject.quote(it) + ",-1,0,0);" } ?: ""
        size = 1f
        val into = book?.entriesIn(chapter).orEmpty()
        val js = SETUP_JS + "\n__folio.apply(" + cfgJson() + ");" + mark + (notesJs?.let { "\n$it;" } ?: "") +
            if (into.isEmpty()) "" else "\n__folio.anchors(" + JSONArray(into.map { it.anchor ?: JSONObject.NULL }) + ");"
        ask(js) { r ->
            if (g == loadGen && into.isNotEmpty()) {
                val a = try { JSONArray(r) } catch (e: Exception) { null }
                starts = a?.let { EpubBook.fromTop(List(it.length()) { i -> it.optInt(i, -1) }) }
                findEntry()
            }
            web.postDelayed({ measure(g, settle = true) }, 70)
        }
    }

    private fun measure(g: Int, settle: Boolean) {
        if (g != loadGen) return
        ask("__folio.info()") { res ->
            if (g != loadGen) return@ask
            val a = try { JSONArray(res) } catch (e: Exception) { null }
            if (a == null) {
                if (settle) { ready = true; settled() }
                return@ask
            }
            if (a.optInt(1) > 0 && !lenient) {
                // badly formed XHTML: retry with the forgiving HTML parser
                lenient = true
                web.loadUrl(urlFor(book!!.spine[chapter].path))
                return@ask
            }
            val newPages = max(1, a.optInt(0, 1))
            docHeightCss = a.optDouble(2, 0.0).toFloat()
            if (!settle) {
                // late fonts / images changed the page count
                if (newPages != pages && !cfg.scroll) {
                    val f = page.toFloat() / pages
                    pages = newPages
                    pageOf(place) { p -> goPage(if (p >= 0) p else floor(f * pages + 1e-4f).toInt()) { report() } }
                } else holdPage(g)
                return@ask
            }
            val keepFrac = page.toFloat() / pages.coerceAtLeast(1)
            pages = newPages
            val t = target ?: landing ?: here(keepFrac) // no target: stay on the same passage
            target = null
            landing = t
            land(t) { landing = null; ready = true; settled() }
            web.postDelayed({ measure(g, settle = false) }, 700)
            web.postDelayed({ holdPage(g) }, 2500)
        }
    }

    private fun here(f: Float): Target = if (place >= 0) Target.Place(place, f) else Target.Frac(f)

    /** Show [t] in the chapter that is loaded and laid out. */
    private fun land(t: Target, then: () -> Unit) {
        when (t) {
            Target.Start -> landFrac(0f, then)
            Target.End -> if (cfg.scroll) landFrac(1f, then) else goPage(pages - 1, moved = true, then)
            is Target.Frac -> landFrac(t.f, then)
            is Target.Place -> pageOf(t.place) { p ->
                if (p < 0) { landFrac(t.f, then); return@pageOf }
                place = t.place
                goPage(p, then = then)
            }
            is Target.Source -> {
                val find = if (t.end >= 0) "__folio.markSrc(${t.page},${t.ch},${t.end})" else "__folio.seek(${t.page},${t.ch})"
                ask(find) { r ->
                    place = r?.toIntOrNull() ?: 0
                    pageOf(place) { p -> goPage(max(0, p), then = then) }
                }
            }
            // these scroll to their spot themselves when scrolling, and otherwise say which page it is on
            is Target.Anchor -> ask("__folio.anchorPage(${JSONObject.quote(t.id)})") { r ->
                goPage(max(0, r?.toIntOrNull() ?: 0), moved = true, then)
            }
            is Target.Find -> ask(findJs(t)) { r ->
                val p = r?.toIntOrNull() ?: -1
                if (p < 0) landFrac(t.pos, then) else goPage(p, moved = true, then)
            }
        }
    }

    private fun landFrac(f: Float, then: () -> Unit) {
        if (cfg.scroll) ask("__folio.scrollFrac($f)") { goPage(0, moved = true, then) }
        else goPage(floor(f * pages + 1e-4f).toInt(), moved = true, then)
    }

    /** The page the word at [o] is on, or -1; when scrolling, scrolls to it. */
    private fun pageOf(o: Int, cb: (Int) -> Unit) {
        if (o < 0) { cb(-1); return }
        ask("__folio.pageOf($o)") { cb(it?.toIntOrNull() ?: -1) }
    }

    /**
     * Show page [p]. [moved]: the reader went there, so the first word on it is the new [place];
     * otherwise only the layout changed and the place stays. When scrolling, the page has been
     * scrolled already and this only notes what is on screen.
     */
    private fun goPage(p: Int, moved: Boolean = false, then: (() -> Unit)? = null) {
        val look = {
            val held = if (moved) -1 else place
            ask(if (cfg.scroll) "__folio.where($held)" else "__folio.go($page,$held)") {
                see(it)
                if (moved) place = seen?.place ?: -1
                then?.invoke()
            }
        }
        // a scroll made by the page itself takes a moment to reach the view
        if (cfg.scroll) { page = 0; web.postDelayed({ look() }, 40) } else { page = p.coerceIn(0, pages - 1); look() }
    }

    /** Takes in what `where()` in the page says is on screen. */
    private fun see(json: String?) {
        val a = try { JSONArray(json) } catch (e: Exception) { null }
        if (a == null || a.length() < 10) { seen = null; ribbons = emptyList(); return }
        span = a.optInt(8, -1) to a.optInt(9, -1)
        findEntry()
        val b = a.optJSONArray(5) ?: JSONArray()
        val on = (0 until b.length()).mapNotNull { b.optJSONArray(it) }
        seen = Seen(a.optInt(0, -1), a.optInt(1, -1), a.optInt(2), a.optInt(3, -1), a.optInt(4), on.map { it.optInt(0) }, a.optInt(6, -1), a.optInt(7))
        ribbons = on.map { q -> floatArrayOf(q.optInt(1) * cssScale, q.optInt(2) * cssScale, q.optInt(3) * cssScale, q.optInt(4).toFloat()) }
    }

    private fun findJs(t: Target.Find): String =
        "__folio.mark(" + JSONObject.quote(findKey ?: "") + "," + t.nth + "," + t.of + "," + t.pos + ")"

    /** Go to [t] in the chapter already showing. */
    private fun jump(t: Target) = land(t) { report() }

    private fun startFrac(): Float = if (layoutScroll) {
        val total = docHeightCss * cssScale
        if (total > 0) (web.scrollY / total).coerceIn(0f, 1f) else 0f
    } else page.toFloat() / pages.coerceAtLeast(1)

    private fun endFrac(): Float = if (layoutScroll) {
        val total = docHeightCss * cssScale
        if (total > 0) ((web.scrollY + web.height) / total).coerceIn(0f, 1f) else 1f
    } else (page + 1f) / pages.coerceAtLeast(1)

    private fun report() {
        listener?.onPosition(chapter, startFrac(), endFrac(), page, if (layoutScroll) 0 else pages, place, seen)
        invalidate()
    }

    // =====================================================================
    // Page turning
    // =====================================================================

    private fun canGo(d: Int): Boolean {
        val b = book ?: return false
        return if (d > 0) page < pages - 1 || chapter < b.spine.size - 1 else page > 0 || chapter > 0
    }

    /** Move the live WebView one screen; [settled] runs when it is there. */
    private fun moveWeb(d: Int) {
        ready = false
        if (d > 0) {
            if (page < pages - 1) goPage(page + 1, moved = true) { ready = true; settled() } else load(chapter + 1, Target.Start)
        } else {
            if (page > 0) goPage(page - 1, moved = true) { ready = true; settled() } else load(chapter - 1, Target.End)
        }
    }

    private fun step(d: Int) {
        dropMark()
        if (book == null) return
        clearPick()
        if (cfg.scroll) { scrollStep(d); return }
        if (turnDir != 0 || !ready) { queued = (queued + d).coerceIn(-3, 3); return }
        if (!canGo(d)) return
        if (cfg.turnStyle == ReaderView.TURN_NONE) moveWeb(d) else startTurn(d, drag = false, x = 0f, y = 0f)
    }

    private fun startTurn(d: Int, drag: Boolean, x: Float, y: Float) {
        val snap = capture()
        if (snap == null) { moveWeb(d); return }
        turnDir = d
        animDone = false
        webSettled = false
        overlay.style = cfg.turnStyle
        overlay.rtl = cfg.rtl
        overlay.twoUp = twoUp
        overlay.paper = cfg.paper
        overlay.ink = cfg.ink
        overlay.dark = cfg.dark
        if (d > 0) { overlay.earlier = snap; overlay.later = null } else { overlay.later = snap; overlay.earlier = null }
        overlay.visibility = View.VISIBLE
        if (drag) overlay.beginDrag(d > 0, x - overlay.left, y - overlay.top)
        else overlay.play(d > 0) { onTurnAnimEnd(true) }
        moveWeb(d)
        invalidate()
    }

    private fun onTurnAnimEnd(completed: Boolean) {
        if (turnDir == 0) return
        animDone = true
        if (!completed) {
            // the reader let go: go back to where we were
            vsId++ // ignore any snapshot callback still pending for the forward move
            webSettled = false
            val back = -turnDir
            if (ready) moveWeb(back) else { queuedBack = back }
        }
        tryFinishTurn()
    }

    private var queuedBack = 0

    /** Take the paper off once the page has been drawn at its place. */
    private fun uncover() {
        if (!covered) return
        val g = loadGen
        fun off() {
            if (g != loadGen || !covered) return
            covered = false
            coveredAt = 0L
            invalidate()
        }
        // after a fold the new size can take a slow phone longer to draw, and the old page would show till then
        val most = if (resized) 1500L else 400L
        if (resized) ask("window.__folio && __folio.fresh()", null)
        resized = false
        drawn { off() }
        // the page may not be drawing just now (the screen is off, say)
        postDelayed({ off() }, most)
    }

    private fun settled() {
        if (book?.fixedLayout == false) ask("window.__folio && __folio.pics()", null)
        report()
        uncover()
        if (turnDir != 0) {
            if (queuedBack != 0) { val b = queuedBack; queuedBack = 0; moveWeb(b); return }
            val id = ++vsId
            drawn {
                if (id != vsId || turnDir == 0) return@drawn
                if (!animDone) {
                    val s = capture()
                    if (turnDir > 0) overlay.later = s else overlay.earlier = s
                }
                webSettled = true
                tryFinishTurn()
            }
        } else if (queued != 0) {
            runQueued()
        }
    }

    private fun tryFinishTurn() {
        if (turnDir == 0 || !animDone || !webSettled) return
        turnDir = 0
        overlay.visibility = View.INVISIBLE
        overlay.earlier = null
        overlay.later = null
        invalidate()
        if (queued != 0) runQueued()
    }

    private fun runQueued() {
        val d = sign(queued.toFloat()).toInt()
        queued -= d
        if (canGo(d)) moveWeb(d) else queued = 0
    }

    private fun abortTurn() {
        overlay.cancelAnim()
        overlay.visibility = View.INVISIBLE
        overlay.earlier = null
        overlay.later = null
        turnDir = 0
        queued = 0
        queuedBack = 0
    }

    /**
     * The page as it is on screen. Taking it counts for the WebView as having shown its latest
     * change, which it then never puts on the screen itself: so afterwards the page is made to
     * draw once more.
     */
    private fun capture(): Bitmap? {
        val w = web.width
        val h = web.height
        if (w <= 0 || h <= 0) return null
        return try {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            c.drawColor(cfg.paper)
            c.translate(-web.scrollX.toFloat(), -web.scrollY.toFloat())
            web.draw(c)
            c.translate(web.scrollX.toFloat(), web.scrollY.toFloat())
            drawRibbons(c)
            ask("__folio.fresh()", null)
            b
        } catch (e: Throwable) {
            null
        }
    }

    // ---------------- scroll mode ----------------

    private fun scrollStep(d: Int) {
        val atEnd = if (d > 0) !web.canScrollVertically(1) else !web.canScrollVertically(-1)
        if (atEnd) {
            val b = book ?: return
            if (d > 0 && chapter < b.spine.size - 1) load(chapter + 1, Target.Start)
            else if (d < 0 && chapter > 0) load(chapter - 1, Target.End)
            return
        }
        scroller.forceFinished(true)
        val dy = ((web.height) * 0.9f * d).roundToInt()
        scroller.startScroll(0, web.scrollY, 0, dy, if (cfg.turnStyle == ReaderView.TURN_NONE) 0 else 280)
        postInvalidateOnAnimation()
    }

    /** How far a larger page has glided on since the finger let it go. */
    private var glideX = 0
    private var glideY = 0

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            if (fixed) {
                if (size <= 1.01f) { scroller.forceFinished(true); return }
                zoomBy(1f, 0f, 0f, (scroller.currX - glideX).toFloat(), (scroller.currY - glideY).toFloat())
                glideX = scroller.currX; glideY = scroller.currY
                postInvalidateOnAnimation()
                return
            }
            web.scrollTo(0, scroller.currY)
            postInvalidateOnAnimation()
            scheduleScrollReport()
        }
    }

    private val scrollReport = Runnable {
        if (!ready || !cfg.scroll) return@Runnable
        ask("__folio.where()") {
            if (!ready) return@ask
            see(it)
            place = seen?.place ?: -1
            report()
        }
    }
    private fun scheduleScrollReport() {
        removeCallbacks(scrollReport)
        postDelayed(scrollReport, 150)
    }

    // =====================================================================
    // Links
    // =====================================================================

    private fun openLink(href: String) {
        val b = book ?: return
        val u = Uri.parse(href)
        if (href.startsWith(PICTURE_LINK)) {
            listener?.onPicture(href.removePrefix(PICTURE_LINK))
        } else if (href.startsWith(NOTE_LINK)) {
            listener?.onNote(href.removePrefix(NOTE_LINK))
        } else if (u.host == HOST) {
            val path = EpubBook.normalize(u.path ?: "")
            val anchor = u.fragment
            val i = b.spineIndexOf(path)
            if (i < 0) { listener?.onDeadLink(); return }
            abortTurn()
            linkReturn = Triple(chapter, startFrac(), place)
            listener?.onLinkJump()
            if (i == chapter && anchor != null && ready) jump(Target.Anchor(anchor))
            else load(i, anchor?.let { Target.Anchor(it) } ?: Target.Start)
        } else if (u.scheme == "http" || u.scheme == "https" || u.scheme == "mailto") {
            listener?.onExternalLink(href)
        }
    }

    /** If (x, y) is on a link, follow it; otherwise run [otherwise]. */
    private fun linkOr(x: Float, y: Float, otherwise: () -> Unit) {
        if (!ready) { otherwise(); return }
        val cx = (x - web.left) / cssScale
        val cy = (y - web.top) / cssScale
        ask("__folio.linkAt($cx,$cy)") { r ->
            val href = try { JSONTokener(r ?: "null").nextValue() as? String } catch (e: Exception) { null }
            if (!href.isNullOrEmpty()) openLink(href) else if (notesJs != null) markOr(cx, cy, otherwise) else otherwise()
        }
    }

    /** The same for a highlight in a PDF's text. */
    private fun markOr(cx: Float, cy: Float, otherwise: () -> Unit) {
        ask("__folio.noteAt($cx,$cy)") { r ->
            val a = try { JSONArray(r) } catch (e: Exception) { null }
            if (a == null || a.length() < 5) { otherwise(); return@ask }
            fun v(i: Int, off: Int) = a.optDouble(i, 0.0).toFloat() * cssScale + off
            listener?.onMarkTap(a.optString(0), RectF(v(1, web.left), v(2, web.top), v(3, web.left), v(4, web.top)))
        }
    }

    // =====================================================================
    // Picking text
    // =====================================================================

    private fun cssX(x: Float) = (x - web.left) / cssScale
    private fun cssY(y: Float) = (y - web.top) / cssScale

    /**
     * The finger has been held still on the page: pick the word under it. A mouse picks at once,
     * and does what [missed] says where there are no words.
     */
    private fun beginPick(missed: (() -> Unit)? = null) {
        if (dragMode != 0 || menuOpen || !ready || turnDir != 0 || book == null) { missed?.invoke(); return }
        removeCallbacks(holdTask)
        // the rest of this touch is a pick: the tap detector must not see it end as a tap
        val now = android.os.SystemClock.uptimeMillis()
        MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, lastX, lastY, 0).also { taps.onTouchEvent(it); it.recycle() }
        pickGesture = true
        picking = true
        val g = ++pickGen
        pickBusy = true
        val x = downX; val y = downY
        ask("__folio.pickStart(${cssX(x)},${cssY(y)})") { r ->
            if (g != pickGen) return@ask
            pickBusy = false
            if (r != "1") { picking = false; pickPending = null; missed?.invoke(); return@ask }
            picked = true
            if (missed == null) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (picking) { showLoupe(lastX, lastY); extendPick(lastX, lastY) } else finishPick()
        }
    }

    /** Move the free end of the picked text to the word under the finger. */
    private fun extendPick(x: Float, y: Float) {
        if (!picked) return
        if (pickBusy) { pickPending = PointF(x, y); return }
        pickBusy = true
        val g = pickGen
        ask("__folio.pickTo(${cssX(x)},${cssY(y)})") {
            if (g != pickGen) return@ask
            pickBusy = false
            runPending()
        }
    }

    private fun runPending() {
        val p = pickPending
        pickPending = null
        if (p != null) extendPick(p.x, p.y) else if (!picking) finishPick()
    }

    /** The finger is up: place the handles and hand the words to the listener. */
    private fun finishPick() {
        if (!picked) return
        val g = pickGen
        ask("__folio.pickInfo()") { r ->
            if (g != pickGen || picking) return@ask
            val a = try { JSONArray(r) } catch (e: Exception) { null }
            val text = a?.optString(0).orEmpty()
            if (a == null || text.isBlank()) { clearPick(); return@ask }
            for (i in 0 until 6) {
                val v = a.optDouble(i + 1, 0.0).toFloat() * cssScale
                handles[i] = v + if (i % 3 == 0) web.left else web.top
            }
            invalidate()
            val anchor = RectF(
                min(handles[0], handles[3]), min(handles[1], handles[4]),
                max(handles[0], handles[3]), max(handles[2], handles[5]),
            )
            listener?.onPick(text, anchor)
        }
    }

    /** -1 = on the start handle, 1 = on the end handle, 0 = neither. */
    private fun handleAt(x: Float, y: Float): Int {
        if (!picked) return 0
        val reach = dp(if (mouse) 12f else 30f)
        if (hypot(x - handles[3], y - handles[5] - dp(8f)) < reach) return 1
        if (hypot(x - handles[0], y - handles[2] - dp(8f)) < reach) return -1
        return 0
    }

    /** Start dragging one handle: the other end stays put. */
    private fun startHandleDrag(which: Int) {
        pickGesture = true
        picking = true
        pickPending = null
        val g = ++pickGen
        pickBusy = true
        listener?.onPick(null, null)
        invalidate()
        ask("__folio.pickHandle($which)") {
            if (g != pickGen) return@ask
            pickBusy = false
            runPending()
        }
    }

    /** The loupe over the finger while picking, so the words under it can be read. */
    private fun showLoupe(x: Float, y: Float) {
        if (mouse) return // no finger over the words
        val m = loupe ?: Magnifier.Builder(this)
            .setSize(dp(150f).toInt(), dp(56f).toInt())
            .setInitialZoom(1.6f)
            .setCornerRadius(dp(28f))
            .setElevation(dp(6f))
            .setDefaultSourceToMagnifierOffset(0, -dp(52f).toInt())
            .build().also { loupe = it }
        m.show(x.coerceIn(0f, width.toFloat()), y.coerceIn(0f, height.toFloat()))
    }

    private fun hideLoupe() {
        loupe?.dismiss()
    }

    // =====================================================================
    // Touch
    // =====================================================================

    private fun zone(x: Float): Int {
        val f = x / width
        return if (f < 0.28f) -1 else if (f > 0.72f) 1 else 0
    }

    private fun tapTurn(z: Int) {
        val forward = if (cfg.rtl) z < 0 else z > 0
        step(if (forward) 1 else -1)
    }

    // ---- zoom, for books of fixed layout ----

    private val fixed get() = book?.fixedLayout == true
    /** How much larger than the screen the page is shown; back to 1 with every page. */
    private var size = 1f
    /** A change of size or place the page is busy with, and what came in meanwhile: times, around x, y, by x, y. */
    private var zoomBusy = false
    private val zoomNext = floatArrayOf(1f, 0f, 0f, 0f, 0f)

    /** Show the page [f] times as large around (x, y), and moved by (dx, dy); view px. */
    private fun zoomBy(f: Float, x: Float, y: Float, dx: Float, dy: Float) {
        if (!ready || !fixed) return
        zoomNext[0] *= f
        zoomNext[1] = cssX(x); zoomNext[2] = cssY(y)
        zoomNext[3] += dx / cssScale; zoomNext[4] += dy / cssScale
        if (!zoomBusy) sendZoom()
    }

    private fun sendZoom() {
        val g = loadGen
        val js = "__folio.zoomBy(" + zoomNext.joinToString(",") + ")"
        dropZoom()
        zoomBusy = true
        ask(js) { r ->
            zoomBusy = false
            if (g != loadGen || !ready) { dropZoom(); return@ask }
            size = r?.toFloatOrNull() ?: 1f
            if (zoomNext[0] != 1f || zoomNext[3] != 0f || zoomNext[4] != 0f) sendZoom()
        }
    }

    private fun dropZoom() { zoomNext.fill(0f); zoomNext[0] = 1f }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var fx = 0f
        private var fy = 0f
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean { fx = d.focusX; fy = d.focusY; return true }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            if (dragMode == 4) zoomBy(d.scaleFactor, d.focusX, d.focusY, d.focusX - fx, d.focusY - fy)
            fx = d.focusX; fy = d.focusY
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private var closedMenu = false

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        // Taps act at once: a double tap in the middle does nothing here, so there is no need to
        // wait out the double-tap time before opening or closing the menu.
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (menuOpen) { listener?.onMenuTap(); closedMenu = true; return true }
            closedMenu = false
            if (putDown) return true
            if (footerIcon.contains(e.x, e.y)) { listener?.onFooterTap(true); return true }
            if (footerTouch.contains(e.x, e.y)) { listener?.onFooterTap(false); return true }
            // on a page of fixed layout a double tap makes it larger, so there a tap waits for a second one
            // a click waits too: a double one picks a word
            if (!mouse && !waits(e)) act(e)
            return true
        }
        private fun waits(e: MotionEvent) = fixed && (size > 1.01f || zone(e.x) == 0)
        private fun act(e: MotionEvent) {
            val z = zone(e.x)
            if (z != 0) linkOr(e.x, e.y) { tapTurn(z) } else linkOr(e.x, e.y) { listener?.onMenuTap() }
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val closed = closedMenu
            closedMenu = false
            if (!closed && !putDown && !menuOpen && (mouse || waits(e)) && !footerIcon.contains(e.x, e.y) && !footerTouch.contains(e.x, e.y)) act(e)
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            // the second tap of one that closed the menu
            if (closedMenu || menuOpen) { closedMenu = false; return true }
            if (footerIcon.contains(e.x, e.y) || footerTouch.contains(e.x, e.y)) return true
            if (mouse) doubleClick = true else twice(e.x, e.y)
            return true
        }
    }).apply { setIsLongpressEnabled(false) }

    /** A double tap at ([x], [y]): makes a page of fixed layout larger, and by the edges turns the page. */
    private fun twice(x: Float, y: Float) {
        val z = zone(x)
        if (fixed && (size > 1.01f || z == 0)) zoomBy(if (size > 1.01f) 1f / size else 2.5f, x, y, 0f, 0f)
        else if (z != 0) tapTurn(z)
    }

    /** A drag with the mouse that began beside the words goes on as any drag. */
    private fun dragOn() {
        if (velocity == null) return // it has ended
        pickGesture = false
        downX = lastX; downY = lastY
    }

    /** The mouse wheel, before the page in the WebView gets it: scrolls, or turns the pages. */
    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.isZoomWheel()) {
            if (book == null || velocity != null || !ready) return true
            dropMark()
            if (fixed) zoomBy(ev.wheelZoom(), ev.x, ev.y, 0f, 0f)
            else wheel.add(ev).let { if (it != 0) listener?.onTextSize(-it) }
            return true
        }
        if (!ev.isWheel()) return super.dispatchGenericMotionEvent(ev)
        if (book == null || velocity != null) return true
        dropMark()
        val (dx, dy) = ev.wheelBy(context)
        if (fixed && size > 1.01f) { scroller.forceFinished(true); zoomBy(1f, ev.x, ev.y, -dx, -dy); return true }
        if (cfg.scroll) {
            if (!ready) return true
            if (dy != 0f && web.canScrollVertically(if (dy > 0) 1 else -1)) {
                clearPick()
                scroller.forceFinished(true)
                val px = (dy + scrollRemainder).toInt()
                scrollRemainder = dy + scrollRemainder - px
                web.scrollBy(0, px)
                wheelMovedAt = ev.eventTime
                scheduleScrollReport()
                return true
            }
            // the end of a chapter: a turn of the wheel after a short stop goes on to the next
            if (ev.eventTime - wheelMovedAt < 350) { wheelMovedAt = ev.eventTime; return true }
        }
        val d = wheel.add(ev)
        if (d != 0) step(d)
        return true
    }

    override fun onInterceptTouchEvent(ev: MotionEvent) = true

    /** This press is of the right button: what it does is done as it goes down. */
    private var rightHeld = false
    /** How far two fingers on a trackpad have moved apart since the text last changed its size. */
    private var spread = 1f

    /** Two fingers on a trackpad, over text that has sizes: a size up or down for each bit they move. */
    private fun textPinch(ev: MotionEvent): Boolean {
        if (fixed || ev.classification != MotionEvent.CLASSIFICATION_PINCH) return false
        removeCallbacks(holdTask)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { dropMark(); spread = 1f }
            MotionEvent.ACTION_MOVE -> {
                for (h in 0 until ev.historySize) spread *= ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_PINCH_SCALE_FACTOR, h)
                spread *= ev.getAxisValue(MotionEvent.AXIS_GESTURE_PINCH_SCALE_FACTOR)
                val d = if (spread > 1.18f) 1 else if (spread < 1 / 1.18f) -1 else 0
                if (d != 0) { spread = 1f; if (!menuOpen) listener?.onTextSize(d) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocity?.recycle()
                velocity = null
                dragMode = 0
                spread = 1f
            }
        }
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            dropMark()
            rightHeld = ev.isRightPress()
            if (rightHeld) rightClick(ev.x, ev.y)
        }
        if (rightHeld || textPinch(ev)) return true
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            pickGesture = false
            mouse = ev.isMousePress()
            mouseTried = false
            doubleClick = false
            putDown = false
            if (picked && !picking) {
                // on a handle: move that end; anywhere else: put the picked words down
                val which = handleAt(ev.x, ev.y)
                if (which != 0) { lastX = ev.x; lastY = ev.y; startHandleDrag(which); return true }
                clearPick()
                // a mouse may go on to pick other words with the same press
                if (mouse) putDown = true
                else { pickGesture = true; return true }
            }
        }
        if (pickGesture) return pickTouch(ev)
        taps.onTouchEvent(ev)
        if (fixed && !menuOpen) {
            if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN && ready && (dragMode == 0 || dragMode == 3 || dragMode == 5)) dragMode = 4
            pinch.onTouchEvent(ev)
            // one finger left of the two: it goes on moving the page
            if (ev.actionMasked == MotionEvent.ACTION_POINTER_UP && dragMode == 4 && ev.pointerCount == 2) {
                val left = 1 - ev.actionIndex
                dragMode = 5
                lastX = ev.getX(left); lastY = ev.getY(left)
                velocity?.clear()
            }
        }
        if (velocity == null) velocity = VelocityTracker.obtain()
        velocity!!.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y; lastY = ev.y; lastX = ev.x
                dragMode = 0
                if (!menuOpen && book != null) postDelayed(holdTask, ViewConfiguration.getLongPressTimeout().toLong())
                overPull = 0f
                scrollRemainder = 0f
                if (!scroller.isFinished) scroller.forceFinished(true)
                pullFromEnd = !web.canScrollVertically(1)
                pullFromStart = !web.canScrollVertically(-1)
                if (doubleClick) {
                    doubleClick = false
                    mouseTried = true
                    val x = ev.x
                    val y = ev.y
                    beginPick(missed = { twice(x, y) })
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                val fromX = lastX
                lastX = ev.x
                if (abs(dx) > touchSlop || abs(dy) > touchSlop || ev.pointerCount > 1) removeCallbacks(holdTask)
                // dragging with a mouse picks words; where there are none under it, it drags the page
                if (mouse && !mouseTried && dragMode == 0 && hypot(dx, dy) > dp(3f)) {
                    mouseTried = true
                    beginPick(missed = ::dragOn)
                    if (pickGesture) return true
                }
                if (dragMode == 0 && !menuOpen && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    dragMode = when {
                        size > 1.01f -> 5
                        cfg.scroll -> if (abs(dy) >= abs(dx)) 2 else 3
                        abs(dx) > abs(dy) * 0.6f -> beginDragTurn(dx)
                        else -> 3
                    }
                }
                when (dragMode) {
                    1 -> overlay.drag(ev.x - overlay.left, ev.y - overlay.top)
                    2 -> {
                        val step = lastY - ev.y + scrollRemainder
                        val px = step.toInt()
                        scrollRemainder = step - px
                        val canMove = if (px > 0) web.canScrollVertically(1) else web.canScrollVertically(-1)
                        if (canMove) web.scrollBy(0, px)
                        else if ((px > 0 && pullFromEnd) || (px < 0 && pullFromStart)) overPull += px
                        scheduleScrollReport()
                    }
                    5 -> zoomBy(1f, ev.x, ev.y, ev.x - fromX, ev.y - lastY)
                }
                lastY = ev.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(holdTask)
                velocity!!.computeCurrentVelocity(1000)
                val vx = velocity!!.xVelocity
                val vy = velocity!!.yVelocity
                when (dragMode) {
                    1 -> if (dragWaits) dragLeft = vx else letGo(vx)
                    2 -> {
                        val b = book
                        if (b != null && abs(overPull) > dp(90f)) {
                            if (overPull > 0 && chapter < b.spine.size - 1) load(chapter + 1, Target.Start)
                            else if (overPull < 0 && chapter > 0) load(chapter - 1, Target.End)
                        } else if (abs(vy) > dp(200f)) {
                            scroller.fling(0, web.scrollY, 0, (-vy).roundToInt(), 0, 0, 0, max(0, (docHeightCss * cssScale - web.height).roundToInt()))
                            postInvalidateOnAnimation()
                        }
                        scheduleScrollReport()
                    }
                    5 -> if (size > 1.01f && hypot(vx, vy) > dp(200f)) {
                        glideX = 0; glideY = 0
                        val far = (max(width, height) * size).roundToInt()
                        scroller.fling(0, 0, vx.roundToInt(), vy.roundToInt(), -far, far, -far, far)
                        postInvalidateOnAnimation()
                    }
                }
                velocity?.recycle()
                velocity = null
                dragMode = 0
            }
        }
        return true
    }

    /**
     * The rest of a touch that picks text (or only put picked text down): the finger moves the
     * free end, lifting it shows the actions. Nothing turns, scrolls or opens the menu.
     */
    private fun pickTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (picking && ev.pointerCount == 1) {
                lastX = ev.x; lastY = ev.y
                showLoupe(ev.x, ev.y)
                extendPick(ev.x, ev.y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocity?.recycle()
                velocity = null
                dragMode = 0
                if (picking) {
                    picking = false
                    hideLoupe()
                    if (!pickBusy) finishPick()
                }
            }
        }
        return true
    }

    /** Horizontal drag started in page mode. Returns the drag mode to use. */
    private fun beginDragTurn(dx: Float): Int {
        val forward = if (cfg.rtl) dx > 0 else dx < 0
        val d = if (forward) 1 else -1
        if (turnDir != 0 || !ready || !canGo(d)) return 3
        if (cfg.turnStyle == ReaderView.TURN_NONE) { moveWeb(d); return 3 }
        // Not from inside the touch itself: a WebView whose picture is taken there (see capture)
        // can go on showing the old page after the turn.
        dragWaits = true
        dragLeft = null
        val x = downX
        val y = downY
        post {
            dragWaits = false
            if (turnDir != 0 || !ready || !canGo(d)) return@post
            startTurn(d, drag = true, x = x, y = y)
            val left = dragLeft
            if (overlay.running) overlay.drag(lastX - overlay.left, lastY - overlay.top)
            if (left != null) letGo(left)
        }
        return 1
    }

    /** A page turn waits to begin under the finger, which meanwhile may have left at speed [dragLeft]. */
    private var dragWaits = false
    private var dragLeft: Float? = null

    private fun letGo(vx: Float) {
        if (overlay.running) overlay.release(vx) { done -> onTurnAnimEnd(done) }
    }

    // =====================================================================
    // Drawing: gutter shadow, texture, footer
    // =====================================================================

    override fun drawChild(c: Canvas, child: View, time: Long): Boolean {
        val more = super.drawChild(c, child, time)
        if (child !== web || !covered) return more
        coverPaint.color = cfg.paper
        c.drawRect(web.left.toFloat(), web.top.toFloat(), web.right.toFloat(), web.bottom.toFloat(), coverPaint)
        if (coveredAt > 0 && SystemClock.uptimeMillis() - coveredAt > SLOW) {
            footPaint.textAlign = Paint.Align.CENTER
            footPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
            footPaint.color = Themes.withAlpha(cfg.ink, 130)
            // with two pages side by side in the middle of the first one, not across the fold
            val at = if (!twoUp) 0.5f else if (cfg.rtl) 0.75f else 0.25f
            c.drawText(context.getString(R.string.opening), web.left + web.width * at, (web.top + web.bottom) / 2f, footPaint)
        }
        return more
    }

    override fun dispatchDraw(c: Canvas) {
        c.drawColor(cfg.paper)
        super.dispatchDraw(c)
        if (twoUp && overlay.visibility != View.VISIBLE) {
            val x = web.left + web.width / 2f
            val w = dp(16f)
            spinePaint.shader = LinearGradient(
                x - w, 0f, x + w, 0f,
                intArrayOf(0, Themes.withAlpha(Color.BLACK, if (cfg.dark) 70 else 30), 0),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP,
            )
            c.drawRect(x - w, web.top.toFloat(), x + w, web.bottom.toFloat(), spinePaint)
        }
        if (overlay.visibility != View.VISIBLE && ribbons.isNotEmpty()) {
            c.save()
            c.translate(web.left.toFloat(), web.top.toFloat())
            drawRibbons(c)
            c.restore()
        }
        texturePaint?.let { c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), it) }
        if (picked && !picking && overlay.visibility != View.VISIBLE) drawHandles(c)
        if (markBoxes.isNotEmpty() && !covered) {
            markPaint.color = cfg.ink
            markPaint.strokeWidth = dp(2f)
            val room = dp(3f)
            for (b in markBoxes) c.drawRoundRect(b.left - room, b.top - room, b.right + room, b.bottom + room, dp(4f), dp(4f), markPaint)
        }
        if (!menuOpen) drawFooter(c) else { footerTouch.setEmpty(); footerIcon.setEmpty() }
    }

    /** A small ribbon in the margin beside the line where each bookmark is. Drawn from the page's corner. */
    private fun drawRibbons(c: Canvas) {
        if (cfg.scroll && ready.not()) return
        ribbonPaint.color = if (cfg.dark) 0xFF8FA693.toInt() else 0xFF6B7F6E.toInt()
        val columns = if (twoUp) 2 else 1
        val colW = web.width / columns.toFloat()
        val w = dp(9f)
        for (r in ribbons) {
            val col = floor(r[0] / colW).coerceIn(0f, columns - 1f)
            // in the outer margin, where the line starts
            val x0 = if (r[3] > 0f) (col + 1) * colW - w - dp(4f) else col * colW + dp(4f)
            val h = (r[2] - r[1]).coerceIn(dp(16f), dp(24f))
            ribbonPath.reset()
            ribbonPath.moveTo(x0, r[1])
            ribbonPath.lineTo(x0 + w, r[1])
            ribbonPath.lineTo(x0 + w, r[1] + h)
            ribbonPath.lineTo(x0 + w / 2, r[1] + h - dp(4f))
            ribbonPath.lineTo(x0, r[1] + h)
            ribbonPath.close()
            c.drawPath(ribbonPath, ribbonPaint)
        }
    }

    /** The two handles of the picked text: drag either one to pick more or less. */
    private fun drawHandles(c: Canvas) {
        val rad = dp(6f)
        for (i in intArrayOf(0, 3)) {
            val x = handles[i]; val top = handles[i + 1]; val bottom = handles[i + 2]
            c.drawRect(x - dp(1f), top, x + dp(1f), bottom, handlePaint)
            c.drawCircle(x, bottom + rad, rad, handlePaint)
        }
    }

    private fun drawFooter(c: Canvas) {
        val b = book ?: return
        if (chapter < 0) return
        footPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        footPaint.color = Themes.withAlpha(cfg.ink, 150)
        val y = height - insetB - dp(8f)
        val pad = dp(26f)
        val foot = footer
        // while a chapter is opening its numbers aren't known yet: the ones before stand
        val old = if (covered && foot == null) lastFoot ?: return else null
        var trail = old?.second ?: foot?.trail
            ?: context.getString(R.string.percent, (b.chapterStart(chapter) * 100 + b.chapterWeight(chapter) * 100 * endFrac()).roundToInt().coerceIn(0, 100))
        // Arabic (right-to-left) interface: the chapter goes on the right, the percentage on the left
        val rtlUi = layoutDirection == View.LAYOUT_DIRECTION_RTL
        footPaint.textAlign = if (rtlUi) Paint.Align.LEFT else Paint.Align.RIGHT
        val icon = foot?.icon
        val shift = if (icon != null) dp(22f) else 0f
        // the number that leads is shown whole, if need be without the other one
        if (foot != null && footPaint.measureText(foot.lead + trail) + dp(24f) + shift > width - insetL - insetR - 2 * pad) trail = ""
        c.drawText(trail, if (rtlUi) insetL + pad else width - insetR - pad, y, footPaint)
        val room = width - insetL - insetR - 2 * pad - footPaint.measureText(trail) - dp(24f) - shift
        val title = old?.first ?: foot?.lead ?: entry?.title ?: b.title
        lastFoot = title to trail
        footPaint.textAlign = if (rtlUi) Paint.Align.RIGHT else Paint.Align.LEFT
        val label = TextUtils.ellipsize(title, android.text.TextPaint(footPaint), room, TextUtils.TruncateAt.END).toString()
        val edge = if (rtlUi) width - insetR - pad else insetL + pad
        val x = if (rtlUi) edge - shift else edge + shift
        c.drawText(label, x, y, footPaint)
        footerIcon.setEmpty()
        footerTouch.setEmpty()
        if (foot == null) return
        // finger-sized: the icon opens the page selector, the words switch the numbering
        val cy = y - footPaint.textSize * 0.35f
        val half = max(dp(24f), footPaint.textSize)
        val low = min(height.toFloat(), cy + half)
        val high = min(cy - half, low - dp(48f))
        if (icon != null) {
            val s = dp(17f)
            val ix = if (rtlUi) edge - s else edge
            val d = footIcon?.takeIf { it.kind == icon } ?: LineIcon(icon, footPaint.color).also { footIcon = it }
            d.color = footPaint.color
            d.setLayoutDirection(layoutDirection)
            d.setBounds(ix.roundToInt(), (cy - s / 2).roundToInt(), (ix + s).roundToInt(), (cy + s / 2).roundToInt())
            d.draw(c)
            footerIcon.set(if (rtlUi) ix - dp(3f) else 0f, high, if (rtlUi) width.toFloat() else ix + s + dp(3f), low)
        }
        val lw = footPaint.measureText(label)
        footerTouch.set(if (rtlUi) x - lw - dp(14f) else x, high, if (rtlUi) x else x + lw + dp(14f), low)
    }

    private var footIcon: LineIcon? = null

    // =====================================================================
    // Counting the screens of every chapter
    // =====================================================================

    /** A second page, never seen, that lays the chapters out one after another to count their screens. */
    private var counter: WebView? = null
    private var countGen = 0
    private var countQueue: List<Int> = emptyList()

    /** What the number of screens in a chapter depends on. */
    fun layoutKey(): String = with(cfg) {
        computeTwoUp()
        listOf(web.width, web.height, dens, twoUp, scroll, zoom, font, spacing, margins).joinToString("_") +
            "_" + resources.configuration.fontScale
    }

    /** Count the screens of [chapters], in that order, reporting each to the listener. Replaces a count that is going on. */
    fun countPages(chapters: List<Int>) {
        if (chapters.isEmpty()) { stopCounting(); return }
        countGen++
        countQueue = chapters
        if (web.width == 0 || gone) return
        val w = counter ?: makeCounter().also { counter = it; addView(it, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)); placeChildren() }
        w.settings.textZoom = cfg.zoom
        countNext()
    }

    fun stopCounting() {
        countGen++
        countQueue = emptyList()
        val w = counter ?: return
        counter = null
        if (!gone) w.stopLoading()
        w.webViewClient = WebViewClient()
        removeView(w)
        w.destroy()
    }

    private fun countNext() {
        val b = book ?: return
        val w = counter ?: return
        val i = countQueue.firstOrNull() ?: run { stopCounting(); return }
        w.loadUrl("https://$HOST/" + b.spine[i].path + "?count=1")
    }

    private fun makeCounter() = WebView(context).apply {
        visibility = View.INVISIBLE
        isFocusable = false
        settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = false
            loadWithOverviewMode = false
            defaultTextEncodingName = "utf-8"
        }
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = serve(request.url)
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            // both pages are drawn by the same process
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) = lost()
            override fun onPageFinished(view: WebView, url: String) {
                val g = countGen
                val i = countQueue.firstOrNull() ?: return
                if (book?.spineIndexOf(EpubBook.normalize(Uri.parse(url).path ?: "")) != i) return
                val scroll = cfg.scroll
                view.evaluateJavascript(SETUP_JS + "\n__folio.apply(" + cfgJson() + ");__folio.info()") { r ->
                    if (g != countGen) return@evaluateJavascript
                    val a = try { JSONArray(r) } catch (e: Exception) { JSONArray() }
                    val n = if (scroll) floor(a.optDouble(2, 0.0) / a.optDouble(3, 1.0).coerceAtLeast(1.0)).toInt() + 1 else a.optInt(0, 1)
                    countQueue = countQueue.drop(1)
                    listener?.onCounted(i, max(1, n))
                    // a breath between chapters, so turning pages stays smooth
                    postDelayed({ if (g == countGen) countNext() }, 60)
                }
            }
        }
    }

    /** Which screen of how many this chapter is on; scrolling counts in screen heights. */
    fun screen(): Pair<Int, Int> {
        if (!layoutScroll) return page to pages
        val h = web.height.coerceAtLeast(1)
        val n = floor(docHeightCss * cssScale / h).toInt() + 1
        return ((web.scrollY + h / 3) / h).coerceIn(0, n - 1) to n
    }

    val columns get() = if (twoUp) 2 else 1

    private fun makeTexture(): Paint {
        val n = 256
        val bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val rnd = java.util.Random(11)
        val px = IntArray(n * n)
        for (i in px.indices) {
            px[i] = if (rnd.nextBoolean()) Color.argb(rnd.nextInt(if (cfg.dark) 14 else 18), 60, 45, 25)
            else Color.argb(rnd.nextInt(if (cfg.dark) 10 else 12), 255, 255, 255)
        }
        bmp.setPixels(px, 0, n, 0, 0, n, n)
        val shader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        shader.setLocalMatrix(Matrix().apply { setScale(1.5f, 1.5f) })
        return Paint(Paint.FILTER_BITMAP_FLAG).apply { this.shader = shader }
    }
}
