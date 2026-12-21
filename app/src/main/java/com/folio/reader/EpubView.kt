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
import android.text.TextUtils
import android.util.TypedValue
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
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
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Reflowable EPUB reading surface. One chapter at a time lives in a WebView, laid out into
 * screen-sized CSS columns (or a plain vertical page in scroll mode). Page turns are animated
 * by [TurnOverlay] from snapshots of the WebView, so curl / slide look the same as for PDFs.
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class EpubView(context: Context) : FrameLayout(context) {

    interface Listener {
        /** [startFrac]/[endFrac]: how far through the chapter the screen starts / ends (0..1). */
        fun onPosition(chapter: Int, startFrac: Float, endFrac: Float, page: Int, pages: Int)
        fun onMenuTap()
        fun onExternalLink(url: String)
        fun onLinkJump()
        fun onFailed(message: String)
        /** Text was picked (press and hold, then slide). [text] null = nothing is picked any more. */
        fun onPick(text: String?, anchor: RectF?) {}
    }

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
    }

    private sealed class Target {
        object Start : Target()
        object End : Target()
        class Frac(val f: Float) : Target()
        class Anchor(val id: String) : Target()
        /** A place search found: the [nth] of [of] matches in the chapter, [pos] of the way through its text. */
        class Find(val nth: Int, val of: Int, val pos: Float) : Target()
    }

    companion object {
        const val HOST = "folio.book"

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
    st.W = W; st.H = H; st.cols = c.cols; st.scroll = c.scroll;
    var s = 'html{background:' + c.paper + ' !important;-webkit-text-size-adjust:100% !important;}';
    s += 'body{background:transparent !important;}';
    if (!c.fxl) {
      s += 'html,body,*{color:' + c.ink + ' !important;}';
      s += '*{background-color:transparent !important;border-color:' + c.line + ' !important;}';
      s += 'a,a *{color:' + c.link + ' !important;}';
      if (c.font) s += 'body,body *:not(code):not(pre):not(kbd):not(samp):not(tt){font-family:' + c.font + ' !important;}';
      s += 'p,li,dd,dt,blockquote,div,td{line-height:' + c.lh + ' !important;}';
      s += 'img,svg,video,image{max-width:100% !important;}';
      s += 'img{height:auto !important;}';
      s += 'pre{white-space:pre-wrap !important;word-wrap:break-word !important;}';
      s += 'table{max-width:100% !important;}';
      var f = [];
      if (c.gray) f.push('grayscale(1)');
      if (c.dim) f.push('brightness(.85)');
      if (f.length) s += 'img,svg,video{filter:' + f.join(' ') + ' !important;}';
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
      s += 'html{width:' + vw + 'px !important;height:' + vh + 'px !important;overflow:hidden !important;transform-origin:0 0;'
        + 'transform:translate(' + ((W - vw * k) / 2) + 'px,' + ((H - vh * k) / 2) + 'px) scale(' + k + ');}';
      s += 'body{margin:0 !important;}';
    }
    s += '::highlight(folio-hits){background-color:' + c.hits + ';}::highlight(folio-hit){background-color:' + c.hit + ';}';
    s += '::highlight(folio-pick){background-color:' + c.pick + ';}';
    styleEl().textContent = s;
    st.rtl = !c.scroll && getComputedStyle(document.body || document.documentElement).direction === 'rtl';
    return 1;
  }
  function scroller(){ return document.body || document.documentElement; }
  function info(){
    var d = document.documentElement, b = document.body;
    var sw = st.scroll ? d.scrollWidth : scroller().scrollWidth;
    var pages = st.scroll ? 1 : Math.max(1, Math.ceil((sw - 1) / st.W));
    var dh = Math.max(d.scrollHeight, b ? b.scrollHeight : 0);
    return [pages, document.getElementsByTagName('parsererror').length, dh, st.H, st.W, st.rtl ? 1 : 0];
  }
  function go(p){ scroller().scrollLeft = st.rtl ? -p * st.W : p * st.W; return p; }
  function scrollFrac(f){ var d = document.documentElement; window.scrollTo(0, f * Math.max(0, d.scrollHeight - st.H)); return 1; }
  function anchorPage(id){
    var e = document.getElementById(id);
    if (!e) { var n = document.getElementsByName(id); e = n && n[0]; }
    if (!e) return -1;
    var r = e.getBoundingClientRect();
    if (st.scroll) { window.scrollTo(0, Math.max(0, r.top + window.scrollY - 12)); return 0; }
    var x = r.left + scroller().scrollLeft;
    return st.rtl ? Math.floor((st.W - 1 - x) / st.W) : Math.floor(x / st.W);
  }
  function linkAt(x, y){
    var e = document.elementFromPoint(x, y);
    while (e && !(e.tagName && e.tagName.toLowerCase() === 'a' && (e.getAttribute('href') || e.getAttribute('xlink:href')))) e = e.parentElement;
    if (!e) return '';
    if (typeof e.href === 'string') return e.href;
    try { return new URL(e.getAttribute('href') || e.getAttribute('xlink:href'), document.baseURI).href; } catch (x) { return ''; }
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
  return {apply: apply, info: info, go: go, scrollFrac: scrollFrac, anchorPage: anchorPage, linkAt: linkAt, mark: mark, unmark: unmark,
    pickStart: pickStart, pickTo: pickTo, pickHandle: pickHandle, pickInfo: pickInfo, pickClear: pickClear};
})();
"""
    }

    var listener: Listener? = null
    var menuOpen = false
        set(v) { field = v; invalidate() }
    val cfg = Config()

    private val web = WebView(context)
    private val overlay = TurnOverlay(context)
    private var book: EpubBook? = null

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
    private var target: Target? = null
    private var twoUp = false
    private var cssScale = 1f       // view px per CSS px
    private var docHeightCss = 0f
    private var linkReturn: Pair<Int, Float>? = null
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
    private var dragMode = 0         // 0 undecided, 1 page turn, 2 vertical scroll, 3 ignored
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
    private var lastX = 0f
    /** Handle positions in view px: x, top, bottom of the start one, then of the end one. */
    private val handles = FloatArray(6)
    private var loupe: Magnifier? = null
    private val holdTask = Runnable { beginPick() }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3C7FD9.toInt() }

    private val footPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.SERIF }
    private val spinePaint = Paint()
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
        }
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        overlay.visibility = View.INVISIBLE
        addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        placeChildren()
    }

    // =====================================================================
    // Public API
    // =====================================================================

    fun open(b: EpubBook, chapter: Int, frac: Float) {
        book = b
        web.setBackgroundColor(cfg.paper)
        texturePaint = if (cfg.texture) makeTexture() else null
        load(chapter.coerceIn(0, b.spine.size - 1), Target.Frac(frac))
    }

    /** Chapter and how far into it the current screen starts, for saving the reading spot. */
    fun position(): Pair<Int, Float> = chapter.coerceAtLeast(0) to startFrac()

    fun goTo(ch: Int, frac: Float) {
        val b = book ?: return
        clearPick()
        abortTurn()
        load(ch.coerceIn(0, b.spine.size - 1), Target.Frac(frac))
    }

    fun goToEntry(e: EpubBook.TocEntry) {
        val b = book ?: return
        clearPick()
        val i = b.spineIndexOf(e.path)
        if (i < 0) return
        abortTurn()
        if (i == chapter && ready && e.anchor != null) jumpToAnchor(e.anchor) else load(i, e.anchor?.let { Target.Anchor(it) } ?: Target.Start)
    }

    /** Go to a place search found ([key] folded): the [nth] of [of] matches in chapter [ch], [pos] through it. */
    fun showFind(key: String, ch: Int, nth: Int, of: Int, pos: Float) {
        val b = book ?: return
        clearPick()
        findKey = key
        abortTurn()
        val t = Target.Find(nth, of, pos)
        if (ch == chapter && ready && loaded) jumpToFind(t) else load(ch.coerceIn(0, b.spine.size - 1), t)
    }

    /** Take the search marks off. */
    fun clearFind() {
        findKey = null
        if (loaded) web.evaluateJavascript("window.__folio && __folio.unmark()", null)
    }

    /** Drop the picked text. [notify] tells the listener (to hide its actions). */
    fun clearPick(notify: Boolean = true) {
        removeCallbacks(holdTask)
        val had = picked || picking
        pickGen++
        picked = false; picking = false; pickBusy = false; pickPending = null
        hideLoupe()
        if (!had) return
        if (loaded) web.evaluateJavascript("window.__folio && __folio.pickClear()", null)
        invalidate()
        if (notify) listener?.onPick(null, null)
    }

    fun hasPick() = picked || picking

    fun canReturnFromLink() = linkReturn != null

    fun returnFromLink() {
        val r = linkReturn ?: return
        linkReturn = null
        goTo(r.first, r.second)
    }

    /** Re-run layout after a setting changed, keeping the reading position. */
    fun relayout() {
        if (book == null || chapter < 0) return
        web.setBackgroundColor(cfg.paper)
        web.settings.textZoom = cfg.zoom
        texturePaint = if (cfg.texture) makeTexture() else null
        computeTwoUp()
        invalidate()
        if (!loaded) return // the chapter being loaded will pick the new settings up itself
        clearPick()
        abortTurn()
        // keep a pending target (an earlier relayout or a link may not have landed yet)
        if (target == null) target = Target.Frac(startFrac())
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

    fun onPause() = web.onPause()
    fun onResume() = web.onResume()

    fun release() {
        removeCallbacks(holdTask)
        hideLoupe()
        overlay.cancelAnim()
        web.stopLoading()
        web.webViewClient = WebViewClient()
        removeView(web)
        web.destroy()
        book = null
    }

    // =====================================================================
    // Loading and layout
    // =====================================================================

    private fun placeChildren() {
        val footer = (dp(26f) + insetB).roundToInt()
        for (v in listOf(web, overlay)) {
            val lp = v.layoutParams as LayoutParams
            lp.setMargins(insetL, insetT + dp(6f).roundToInt(), insetR, footer)
            v.layoutParams = lp
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (book != null && chapter >= 0) {
            // let the WebView take its new size first, then re-paginate
            removeCallbacks(relayoutTask)
            postDelayed(relayoutTask, 120)
        }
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
        "https://$HOST/" + path.split('/').joinToString("/") { Uri.encode(it) } + if (lenient) "?lenient=1" else ""

    private fun load(index: Int, t: Target) {
        val b = book ?: return
        clearPick()
        loadGen++
        chapter = index
        target = t
        ready = false
        loaded = false
        lenient = false
        page = 0
        pages = 1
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
            val bytes = try { b.open(path)?.use { it.readBytes() } } catch (e: Exception) { null }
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
    }.toString()

    private fun blendHex(a: Int, b: Int, k: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * k).roundToInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * k).roundToInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).roundToInt(),
    )

    private fun setup() {
        val g = loadGen
        layoutScroll = cfg.scroll
        // with a search open, mark its words in this chapter too (a Find target marks them itself)
        val mark = findKey?.takeIf { target !is Target.Find }?.let { "\n__folio.mark(" + JSONObject.quote(it) + ",-1,0,0);" } ?: ""
        web.evaluateJavascript(SETUP_JS + "\n__folio.apply(" + cfgJson() + ");" + mark) {
            web.postDelayed({ measure(g, settle = true) }, 70)
        }
    }

    private fun measure(g: Int, settle: Boolean) {
        if (g != loadGen) return
        web.evaluateJavascript("__folio.info()") { res ->
            if (g != loadGen) return@evaluateJavascript
            val a = try { JSONArray(res) } catch (e: Exception) { null }
            if (a == null) {
                if (settle) { ready = true; settled() }
                return@evaluateJavascript
            }
            if (a.optInt(1) > 0 && !lenient) {
                // badly formed XHTML: retry with the forgiving HTML parser
                lenient = true
                web.loadUrl(urlFor(book!!.spine[chapter].path))
                return@evaluateJavascript
            }
            val newPages = max(1, a.optInt(0, 1))
            docHeightCss = a.optDouble(2, 0.0).toFloat()
            if (!settle) {
                // late fonts / images changed the page count
                if (newPages != pages && !cfg.scroll) {
                    val f = page.toFloat() / pages
                    pages = newPages
                    goPage(floor(f * pages + 1e-4f).toInt()) { report() }
                }
                return@evaluateJavascript
            }
            val keepFrac = page.toFloat() / pages.coerceAtLeast(1)
            pages = newPages
            val t = target ?: Target.Frac(keepFrac) // no target: stay on the same passage
            target = null
            when {
                cfg.scroll -> {
                    val f = when (t) {
                        Target.End -> 1f
                        is Target.Frac -> t.f
                        else -> 0f
                    }
                    if (t is Target.Anchor) {
                        web.evaluateJavascript("__folio.anchorPage(${JSONObject.quote(t.id)})") { web.postDelayed({ ready = true; settled() }, 40) }
                    } else if (t is Target.Find) {
                        web.evaluateJavascript(findJs(t)) { web.postDelayed({ ready = true; settled() }, 40) }
                    } else {
                        web.evaluateJavascript("__folio.scrollFrac($f)") { web.postDelayed({ ready = true; settled() }, 40) }
                    }
                }
                t is Target.Anchor -> web.evaluateJavascript("__folio.anchorPage(${JSONObject.quote(t.id)})") { r ->
                    val p = r?.toIntOrNull() ?: 0
                    goPage(if (p < 0) 0 else p) { ready = true; settled() }
                }
                t is Target.Find -> web.evaluateJavascript(findJs(t)) { r ->
                    val p = r?.toIntOrNull() ?: -1
                    goPage(if (p < 0) floor(t.pos * pages).toInt() else p) { ready = true; settled() }
                }
                else -> {
                    val p = when (t) {
                        Target.End -> pages - 1
                        is Target.Frac -> floor(t.f * pages + 1e-4f).toInt()
                        else -> 0
                    }
                    goPage(p) { ready = true; settled() }
                }
            }
            web.postDelayed({ measure(g, settle = false) }, 700)
        }
    }

    private fun goPage(p: Int, then: (() -> Unit)? = null) {
        page = p.coerceIn(0, pages - 1)
        web.evaluateJavascript("__folio.go($page)") { then?.invoke() }
    }

    private fun findJs(t: Target.Find): String =
        "__folio.mark(" + JSONObject.quote(findKey ?: "") + "," + t.nth + "," + t.of + "," + t.pos + ")"

    /** A place search found, in the chapter already showing. */
    private fun jumpToFind(t: Target.Find) {
        web.evaluateJavascript(findJs(t)) { r ->
            val p = r?.toIntOrNull() ?: -1
            if (cfg.scroll) { report(); return@evaluateJavascript }
            goPage(if (p < 0) floor(t.pos * pages).toInt() else p) { report() }
        }
    }

    private fun jumpToAnchor(id: String) {
        web.evaluateJavascript("__folio.anchorPage(${JSONObject.quote(id)})") { r ->
            val p = r?.toIntOrNull() ?: -1
            if (cfg.scroll) { report(); return@evaluateJavascript }
            if (p >= 0) goPage(p) { report() }
        }
    }

    private fun startFrac(): Float = if (layoutScroll) {
        val total = docHeightCss * cssScale
        if (total > 0) (web.scrollY / total).coerceIn(0f, 1f) else 0f
    } else page.toFloat() / pages.coerceAtLeast(1)

    private fun endFrac(): Float = if (layoutScroll) {
        val total = docHeightCss * cssScale
        if (total > 0) ((web.scrollY + web.height) / total).coerceIn(0f, 1f) else 1f
    } else (page + 1f) / pages.coerceAtLeast(1)

    private fun report() {
        listener?.onPosition(chapter, startFrac(), endFrac(), page, if (layoutScroll) 0 else pages)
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
            if (page < pages - 1) goPage(page + 1) { ready = true; settled() } else load(chapter + 1, Target.Start)
        } else {
            if (page > 0) goPage(page - 1) { ready = true; settled() } else load(chapter - 1, Target.End)
        }
    }

    private fun step(d: Int) {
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

    private fun settled() {
        report()
        if (turnDir != 0) {
            if (queuedBack != 0) { val b = queuedBack; queuedBack = 0; moveWeb(b); return }
            val id = ++vsId
            web.postVisualStateCallback(id, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (requestId != vsId || turnDir == 0) return
                    if (!animDone) {
                        val s = capture()
                        if (turnDir > 0) overlay.later = s else overlay.earlier = s
                    }
                    webSettled = true
                    tryFinishTurn()
                }
            })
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

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            web.scrollTo(0, scroller.currY)
            postInvalidateOnAnimation()
            scheduleScrollReport()
        }
    }

    private val scrollReport = Runnable { report() }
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
        if (u.host == HOST) {
            val path = EpubBook.normalize(u.path ?: "")
            val anchor = u.fragment
            val i = b.spineIndexOf(path)
            if (i < 0) return
            abortTurn()
            linkReturn = position()
            listener?.onLinkJump()
            if (i == chapter && anchor != null && ready) jumpToAnchor(anchor)
            else load(i, anchor?.let { Target.Anchor(it) } ?: Target.Start)
        } else if (u.scheme == "http" || u.scheme == "https" || u.scheme == "mailto") {
            listener?.onExternalLink(href)
        }
    }

    /** If (x, y) is on a link, follow it; otherwise run [otherwise]. */
    private fun linkOr(x: Float, y: Float, otherwise: () -> Unit) {
        if (!ready || book?.fixedLayout == true) { otherwise(); return }
        val cx = (x - web.left) / cssScale
        val cy = (y - web.top) / cssScale
        web.evaluateJavascript("__folio.linkAt($cx,$cy)") { r ->
            val href = try { JSONTokener(r ?: "null").nextValue() as? String } catch (e: Exception) { null }
            if (!href.isNullOrEmpty()) openLink(href) else otherwise()
        }
    }

    // =====================================================================
    // Picking text
    // =====================================================================

    private fun cssX(x: Float) = (x - web.left) / cssScale
    private fun cssY(y: Float) = (y - web.top) / cssScale

    /** The finger has been held still on the page: pick the word under it. */
    private fun beginPick() {
        if (dragMode != 0 || menuOpen || !ready || turnDir != 0 || book == null) return
        // the rest of this touch is a pick: the tap detector must not see it end as a tap
        val now = android.os.SystemClock.uptimeMillis()
        MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, lastX, lastY, 0).also { taps.onTouchEvent(it); it.recycle() }
        pickGesture = true
        picking = true
        val g = ++pickGen
        pickBusy = true
        val x = downX; val y = downY
        web.evaluateJavascript("__folio.pickStart(${cssX(x)},${cssY(y)})") { r ->
            if (g != pickGen) return@evaluateJavascript
            pickBusy = false
            if (r != "1") { picking = false; return@evaluateJavascript }
            picked = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (picking) { showLoupe(lastX, lastY); extendPick(lastX, lastY) } else finishPick()
        }
    }

    /** Move the free end of the picked text to the word under the finger. */
    private fun extendPick(x: Float, y: Float) {
        if (!picked) return
        if (pickBusy) { pickPending = PointF(x, y); return }
        pickBusy = true
        val g = pickGen
        web.evaluateJavascript("__folio.pickTo(${cssX(x)},${cssY(y)})") {
            if (g != pickGen) return@evaluateJavascript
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
        web.evaluateJavascript("__folio.pickInfo()") { r ->
            if (g != pickGen || picking) return@evaluateJavascript
            val a = try { JSONArray(r) } catch (e: Exception) { null }
            val text = a?.optString(0).orEmpty()
            if (a == null || text.isBlank()) { clearPick(); return@evaluateJavascript }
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
        val reach = dp(30f)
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
        web.evaluateJavascript("__folio.pickHandle($which)") {
            if (g != pickGen) return@evaluateJavascript
            pickBusy = false
            runPending()
        }
    }

    /** The loupe over the finger while picking, so the words under it can be read. */
    private fun showLoupe(x: Float, y: Float) {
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

    private var closedMenu = false

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        // Taps act at once: a double tap in the middle does nothing here, so there is no need to
        // wait out the double-tap time before opening or closing the menu.
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (menuOpen) { listener?.onMenuTap(); closedMenu = true; return true }
            closedMenu = false
            val z = zone(e.x)
            if (z != 0) linkOr(e.x, e.y) { tapTurn(z) } else linkOr(e.x, e.y) { listener?.onMenuTap() }
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            closedMenu = false
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            // the second tap of one that closed the menu
            if (closedMenu || menuOpen) { closedMenu = false; return true }
            val z = zone(e.x)
            if (z != 0) tapTurn(z)
            return true
        }
    }).apply { setIsLongpressEnabled(false) }

    override fun onInterceptTouchEvent(ev: MotionEvent) = true

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            pickGesture = false
            if (picked && !picking) {
                // on a handle: move that end; anywhere else: put the picked words down
                val which = handleAt(ev.x, ev.y)
                if (which != 0) { lastX = ev.x; lastY = ev.y; startHandleDrag(which); return true }
                clearPick()
                pickGesture = true
                return true
            }
        }
        if (pickGesture) return pickTouch(ev)
        taps.onTouchEvent(ev)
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
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                lastX = ev.x
                if (abs(dx) > touchSlop || abs(dy) > touchSlop || ev.pointerCount > 1) removeCallbacks(holdTask)
                if (dragMode == 0 && !menuOpen && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    dragMode = when {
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
                }
                lastY = ev.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(holdTask)
                velocity!!.computeCurrentVelocity(1000)
                val vx = velocity!!.xVelocity
                val vy = velocity!!.yVelocity
                when (dragMode) {
                    1 -> if (overlay.running) overlay.release(vx) { done -> onTurnAnimEnd(done) }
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
        startTurn(d, drag = true, x = downX, y = downY)
        return if (overlay.running) 1 else 3
    }

    // =====================================================================
    // Drawing: gutter shadow, texture, footer
    // =====================================================================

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
        texturePaint?.let { c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), it) }
        if (picked && !picking && overlay.visibility != View.VISIBLE) drawHandles(c)
        if (!menuOpen) drawFooter(c)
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
        val pct = context.getString(R.string.percent, (b.chapterStart(chapter) * 100 + b.chapterWeight(chapter) * 100 * endFrac()).roundToInt().coerceIn(0, 100))
        // Arabic (right-to-left) interface: the chapter goes on the right, the percentage on the left
        val rtlUi = layoutDirection == View.LAYOUT_DIRECTION_RTL
        footPaint.textAlign = if (rtlUi) Paint.Align.LEFT else Paint.Align.RIGHT
        c.drawText(pct, if (rtlUi) insetL + pad else width - insetR - pad, y, footPaint)
        val room = width - insetL - insetR - 2 * pad - footPaint.measureText(pct) - dp(24f)
        val title = b.chapterTitle(chapter) ?: b.title
        footPaint.textAlign = if (rtlUi) Paint.Align.RIGHT else Paint.Align.LEFT
        val label = TextUtils.ellipsize(title, android.text.TextPaint(footPaint), room, TextUtils.TruncateAt.END).toString()
        c.drawText(label, if (rtlUi) width - insetR - pad else insetL + pad, y, footPaint)
    }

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
