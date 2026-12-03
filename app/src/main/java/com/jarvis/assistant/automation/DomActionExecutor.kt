package com.jarvis.assistant.automation

import android.webkit.WebView
import org.json.JSONObject

data class DomActionCandidate(
    val id: String,
    val tag: String,
    val text: String,
    val category: String,
    val selector: String,
    val enabled: Boolean,
    val priority: Int,
    val rect: DomElementRect
)

data class DomInspectionSnapshot(
    val url: String = "",
    val title: String = "",
    val hasRecaptcha: Boolean = false,
    val hasHcaptcha: Boolean = false,
    val hasCloudflareTurnstile: Boolean = false,
    val hasGenericCaptcha: Boolean = false,
    val hasOtpChallenge: Boolean = false,
    val captchaSelector: String? = null,
    val hasGoogleOAuthOption: Boolean = false,
    val googleOAuthLabel: String = "",
    val googleOAuthSelector: String? = null,
    val hasPasswordForm: Boolean = false,
    val disabledWaitButton: DomActionCandidate? = null,
    val timerHints: List<String> = emptyList(),
    val actionCandidates: List<DomActionCandidate> = emptyList()
)

/**
 * Executes controlled, non-logging DOM inspections, safe clicks, scrolling, and credential entry
 * inside the active Android WebView.
 */
object DomActionExecutor {

    private val INSPECT_SCRIPT = """
        (function() {
          try {
            var vw = Math.max(window.innerWidth || 0, document.documentElement.clientWidth || 0, 1);
            var vh = Math.max(window.innerHeight || 0, document.documentElement.clientHeight || 0, 1);
            var vv = window.visualViewport || { scale: 1, offsetLeft: 0, offsetTop: 0 };
            var vScale = Number(vv.scale || 1);
            var vOffX = Number(vv.offsetLeft || 0);
            var vOffY = Number(vv.offsetTop || 0);

            function isVisible(el) {
              if (!el) return false;
              var style = window.getComputedStyle(el);
              if (!style || style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity || '1') < 0.05) return false;
              var r = el.getBoundingClientRect();
              return r.width >= 4 && r.height >= 4;
            }

            function buildSelector(el) {
              if (!el || !el.tagName) return '';
              if (el.id && /^[A-Za-z0-9_-]+$/.test(el.id)) return '#' + el.id;
              var tag = el.tagName.toLowerCase();
              var path = [];
              var cur = el;
              for (var depth = 0; cur && cur.nodeType === 1 && depth < 4; depth++) {
                var part = cur.tagName.toLowerCase();
                if (cur.id && /^[A-Za-z0-9_-]+$/.test(cur.id)) {
                  path.unshift('#' + cur.id);
                  break;
                }
                var parent = cur.parentElement;
                if (parent) {
                  var sameTag = Array.prototype.filter.call(parent.children, function(c) { return c.tagName === cur.tagName; });
                  if (sameTag.length > 1) {
                    part += ':nth-of-type(' + (sameTag.indexOf(cur) + 1) + ')';
                  }
                }
                path.unshift(part);
                cur = parent;
              }
              return path.join(' > ') || tag;
            }

            function toRect(el) {
              var r = el.getBoundingClientRect();
              return {
                left: r.left, top: r.top, width: r.width, height: r.height,
                vw: vw, vh: vh, scale: vScale, offX: vOffX, offY: vOffY
              };
            }

            var bodyText = ((document.body && document.body.innerText) || '').slice(0, 6000);
            var lowerBody = bodyText.toLowerCase();

            var recaptchaEl = document.querySelector('.g-recaptcha, iframe[src*="recaptcha"], #recaptcha');
            var hcaptchaEl = document.querySelector('.h-captcha, iframe[src*="hcaptcha"]');
            var cfEl = document.querySelector('.cf-turnstile, iframe[src*="challenges.cloudflare.com"], #challenge-stage, #cf-wrapper');
            var hasRecaptcha = !!recaptchaEl;
            var hasHcaptcha = !!hcaptchaEl;
            var hasCloudflare = !!cfEl || lowerBody.indexOf('just a moment') !== -1 && lowerBody.indexOf('cloudflare') !== -1;
            var hasGenericCaptcha = lowerBody.indexOf('verify you are human') !== -1 ||
              lowerBody.indexOf('not a robot') !== -1 ||
              lowerBody.indexOf('complete the captcha') !== -1 ||
              lowerBody.indexOf('security check') !== -1;
            var hasOtp = !!document.querySelector('input[autocomplete="one-time-code"], input[name*="otp" i], input[name*="2fa" i]') ||
              lowerBody.indexOf('verification code') !== -1 && lowerBody.indexOf('enter code') !== -1;

            var captchaEl = recaptchaEl || hcaptchaEl || cfEl;
            var captchaSelector = captchaEl ? buildSelector(captchaEl) : null;

            var googleBtn = null;
            var googleLabel = '';
            var clickables = Array.prototype.slice.call(
              document.querySelectorAll('a, button, input[type="button"], input[type="submit"], [role="button"], .skip, .close, .btn')
            );
            for (var i = 0; i < clickables.length; i++) {
              var c = clickables[i];
              if (!isVisible(c)) continue;
              var t = ((c.innerText || c.value || c.getAttribute('aria-label') || '') + '').trim();
              var tl = t.toLowerCase();
              var href = (c.getAttribute('href') || '').toLowerCase();
              if (tl.indexOf('continue with google') !== -1 ||
                  tl.indexOf('sign in with google') !== -1 ||
                  tl.indexOf('login with google') !== -1 ||
                  href.indexOf('accounts.google.com') !== -1) {
                googleBtn = c;
                googleLabel = t || 'Continue with Google';
                break;
              }
            }

            var passwordInput = Array.prototype.slice.call(document.querySelectorAll('input[type="password"]'))
              .find(function(inp) { return isVisible(inp); });
            var hasPasswordForm = !!passwordInput;

            var timerHints = [];
            var timerNodes = Array.prototype.slice.call(
              document.querySelectorAll('[id*="timer" i], [class*="timer" i], [id*="countdown" i], [class*="countdown" i], button[disabled], [aria-disabled="true"], span, p, div')
            );
            for (var j = 0; j < timerNodes.length && timerHints.length < 10; j++) {
              var tn = timerNodes[j];
              if (!isVisible(tn) || tn.children.length > 2) continue;
              var txt = (tn.innerText || tn.textContent || '').trim();
              if (!txt || txt.length > 90) continue;
              if (/\b\d{1,2}:[0-5]\d\b/.test(txt) || /(please\s+wait|wait|seconds?|countdown|অপেক্ষা|সেকেন্ড)/i.test(txt)) {
                timerHints.push(txt);
              }
            }

            var disabledWaitButton = null;
            var candidates = [];
            for (var k = 0; k < clickables.length; k++) {
              var el = clickables[k];
              if (!isVisible(el)) continue;
              var label = ((el.innerText || el.value || el.getAttribute('aria-label') || el.getAttribute('title') || '') + '').replace(/\s+/g, ' ').trim();
              var ll = label.toLowerCase();
              var disabled = !!el.disabled || el.getAttribute('aria-disabled') === 'true' || el.classList.contains('disabled');

              if (disabled && /(wait|second|timer|অপেক্ষা|\d+s|\d{1,2}:\d{2})/i.test(ll) && !disabledWaitButton) {
                disabledWaitButton = {
                  id: 'wait_btn_' + k,
                  tag: el.tagName.toLowerCase(),
                  text: label.slice(0, 64),
                  category: 'wait_timer',
                  selector: buildSelector(el),
                  enabled: false,
                  priority: 0,
                  rect: toRect(el)
                };
                continue;
              }
              if (disabled) continue;

              var cls = ((el.className || '') + ' ' + (el.id || '')).toLowerCase();
              var category = '';
              var priority = 0;

              if (/^(skip|skip ad|skip ads|skip video)$/.test(ll) || ll.indexOf('skip ad') !== -1 || cls.indexOf('skip') !== -1) {
                category = 'skip_ad';
                priority = 100;
              } else if (ll === 'x' || ll === '×' || ll === '✕' || /^(close|close ad|dismiss|no thanks)$/.test(ll) || (cls.indexOf('close') !== -1 && label.length <= 16)) {
                category = 'close_overlay';
                priority = 92;
              } else if (/(get link|continue|proceed|go to link|open link|download now|download|next step|next|submit|verify link)/.test(ll)) {
                category = 'continue';
                priority = 80;
              } else if (/(accept|agree|allow|got it|ok)/.test(ll) && label.length <= 24) {
                category = 'consent';
                priority = 65;
              }

              if (category) {
                candidates.push({
                  id: 'cand_' + k,
                  tag: el.tagName.toLowerCase(),
                  text: label.slice(0, 64),
                  category: category,
                  selector: buildSelector(el),
                  enabled: true,
                  priority: priority,
                  rect: toRect(el)
                });
              }
            }

            candidates.sort(function(a, b) { return b.priority - a.priority; });

            return JSON.stringify({
              url: window.location.href || '',
              title: document.title || '',
              hasRecaptcha: hasRecaptcha,
              hasHcaptcha: hasHcaptcha,
              hasCloudflareTurnstile: hasCloudflare,
              hasGenericCaptcha: hasGenericCaptcha,
              hasOtpChallenge: hasOtp,
              captchaSelector: captchaSelector,
              hasGoogleOAuthOption: !!googleBtn,
              googleOAuthLabel: googleLabel,
              googleOAuthSelector: googleBtn ? buildSelector(googleBtn) : null,
              hasPasswordForm: hasPasswordForm,
              disabledWaitButton: disabledWaitButton,
              timerHints: timerHints,
              actionCandidates: candidates.slice(0, 12)
            });
          } catch (e) {
            return JSON.stringify({ url: window.location.href || '', error: String(e) });
          }
        })();
    """.trimIndent()

    fun inspectPage(webView: WebView, onResult: (DomInspectionSnapshot) -> Unit) {
        webView.evaluateJavascript(INSPECT_SCRIPT) { raw ->
            onResult(parseInspectionJson(raw))
        }
    }

    internal fun parseInspectionJson(rawEvaluateResult: String?): DomInspectionSnapshot {
        if (rawEvaluateResult.isNullOrBlank() || rawEvaluateResult == "null") {
            return DomInspectionSnapshot()
        }
        return runCatching {
            val unquoted = if (rawEvaluateResult.startsWith("\"") && rawEvaluateResult.endsWith("\"")) {
                JSONObject("{\"v\":$rawEvaluateResult}").getString("v")
            } else {
                rawEvaluateResult
            }
            val json = JSONObject(unquoted)
            val hintsArr = json.optJSONArray("timerHints")
            val hints = buildList {
                if (hintsArr != null) {
                    for (i in 0 until hintsArr.length()) {
                        hintsArr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }
            val candArr = json.optJSONArray("actionCandidates")
            val candidates = buildList {
                if (candArr != null) {
                    for (i in 0 until candArr.length()) {
                        parseCandidate(candArr.optJSONObject(i))?.let(::add)
                    }
                }
            }
            DomInspectionSnapshot(
                url = json.optString("url", ""),
                title = json.optString("title", ""),
                hasRecaptcha = json.optBoolean("hasRecaptcha", false),
                hasHcaptcha = json.optBoolean("hasHcaptcha", false),
                hasCloudflareTurnstile = json.optBoolean("hasCloudflareTurnstile", false),
                hasGenericCaptcha = json.optBoolean("hasGenericCaptcha", false),
                hasOtpChallenge = json.optBoolean("hasOtpChallenge", false),
                captchaSelector = json.optString("captchaSelector").takeIf { it.isNotBlank() && it != "null" },
                hasGoogleOAuthOption = json.optBoolean("hasGoogleOAuthOption", false),
                googleOAuthLabel = json.optString("googleOAuthLabel", ""),
                googleOAuthSelector = json.optString("googleOAuthSelector").takeIf { it.isNotBlank() && it != "null" },
                hasPasswordForm = json.optBoolean("hasPasswordForm", false),
                disabledWaitButton = parseCandidate(json.optJSONObject("disabledWaitButton")),
                timerHints = hints,
                actionCandidates = candidates
            )
        }.getOrDefault(DomInspectionSnapshot())
    }

    private fun parseCandidate(obj: JSONObject?): DomActionCandidate? {
        if (obj == null) return null
        val rectObj = obj.optJSONObject("rect") ?: return null
        val rect = DomElementRect(
            leftCss = rectObj.optDouble("left", 0.0).toFloat(),
            topCss = rectObj.optDouble("top", 0.0).toFloat(),
            widthCss = rectObj.optDouble("width", 0.0).toFloat(),
            heightCss = rectObj.optDouble("height", 0.0).toFloat(),
            viewportWidthCss = rectObj.optDouble("vw", 360.0).toFloat(),
            viewportHeightCss = rectObj.optDouble("vh", 640.0).toFloat(),
            visualScale = rectObj.optDouble("scale", 1.0).toFloat(),
            visualOffsetLeftCss = rectObj.optDouble("offX", 0.0).toFloat(),
            visualOffsetTopCss = rectObj.optDouble("offY", 0.0).toFloat()
        )
        return DomActionCandidate(
            id = obj.optString("id", ""),
            tag = obj.optString("tag", "button"),
            text = obj.optString("text", ""),
            category = obj.optString("category", ""),
            selector = obj.optString("selector", ""),
            enabled = obj.optBoolean("enabled", true),
            priority = obj.optInt("priority", 0),
            rect = rect
        )
    }

    fun scrollElementIntoView(
        webView: WebView,
        selector: String,
        onReadyRect: (DomElementRect?) -> Unit
    ) {
        val quotedSelector = JSONObject.quote(selector)
        val js = """
            (function() {
              try {
                var el = document.querySelector($quotedSelector);
                if (!el) return null;
                el.scrollIntoView({ behavior: 'auto', block: 'center', inline: 'center' });
                var r = el.getBoundingClientRect();
                var vw = Math.max(window.innerWidth || 0, document.documentElement.clientWidth || 0, 1);
                var vh = Math.max(window.innerHeight || 0, document.documentElement.clientHeight || 0, 1);
                var vv = window.visualViewport || { scale: 1, offsetLeft: 0, offsetTop: 0 };
                return JSON.stringify({
                  left: r.left, top: r.top, width: r.width, height: r.height,
                  vw: vw, vh: vh,
                  scale: Number(vv.scale || 1),
                  offX: Number(vv.offsetLeft || 0),
                  offY: Number(vv.offsetTop || 0)
                });
              } catch (e) { return null; }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { raw ->
            if (raw.isNullOrBlank() || raw == "null") {
                onReadyRect(null)
            } else {
                val rect = runCatching {
                    val unquoted = if (raw.startsWith("\"") && raw.endsWith("\"")) {
                        JSONObject("{\"v\":$raw}").getString("v")
                    } else raw
                    val o = JSONObject(unquoted)
                    DomElementRect(
                        leftCss = o.optDouble("left", 0.0).toFloat(),
                        topCss = o.optDouble("top", 0.0).toFloat(),
                        widthCss = o.optDouble("width", 0.0).toFloat(),
                        heightCss = o.optDouble("height", 0.0).toFloat(),
                        viewportWidthCss = o.optDouble("vw", 360.0).toFloat(),
                        viewportHeightCss = o.optDouble("vh", 640.0).toFloat(),
                        visualScale = o.optDouble("scale", 1.0).toFloat(),
                        visualOffsetLeftCss = o.optDouble("offX", 0.0).toFloat(),
                        visualOffsetTopCss = o.optDouble("offY", 0.0).toFloat()
                    )
                }.getOrNull()
                onReadyRect(rect)
            }
        }
    }

    fun clickCandidate(webView: WebView, candidate: DomActionCandidate, onComplete: (Boolean) -> Unit) {
        val quotedSelector = JSONObject.quote(candidate.selector)
        val js = """
            (function() {
              try {
                var el = document.querySelector($quotedSelector);
                if (!el) return false;
                el.focus && el.focus();
                ['pointerdown', 'mousedown', 'mouseup', 'pointerup'].forEach(function(evt) {
                  try {
                    el.dispatchEvent(new MouseEvent(evt, { bubbles: true, cancelable: true, view: window }));
                  } catch(_) {}
                });
                el.click();
                return true;
              } catch (e) {
                return false;
              }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { raw ->
            onComplete(raw == "true")
        }
    }

    /**
     * Inserts credentials into active visible login inputs inside a one-shot non-logging closure,
     * triggering native React/Angular/Vue input events without touching window globals or console logs.
     */
    fun submitCredentialsSecurely(
        webView: WebView,
        email: String,
        password: String,
        onResult: (Boolean) -> Unit
    ) {
        val quotedEmail = JSONObject.quote(email)
        val quotedPass = JSONObject.quote(password)
        val js = """
            (function(userEmail, userSecret) {
              try {
                var nativeSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                function assignValue(input, val) {
                  if (!input) return false;
                  input.focus();
                  if (nativeSetter) {
                    nativeSetter.call(input, val);
                  } else {
                    input.value = val;
                  }
                  input.dispatchEvent(new Event('input', { bubbles: true }));
                  input.dispatchEvent(new Event('change', { bubbles: true }));
                  input.dispatchEvent(new Event('blur', { bubbles: true }));
                  return true;
                }
                var passInputs = Array.prototype.slice.call(document.querySelectorAll('input[type="password"]'))
                  .filter(function(i) {
                    var s = window.getComputedStyle(i);
                    return s && s.display !== 'none' && s.visibility !== 'hidden';
                  });
                var passField = passInputs[0];
                if (!passField) return false;

                var form = passField.form || passField.closest('form') || document;
                var userCandidates = Array.prototype.slice.call(
                  form.querySelectorAll('input[type="email"], input[autocomplete="username"], input[name*="email" i], input[name*="user" i], input[name*="login" i], input[type="text"]')
                ).filter(function(i) {
                  if (i === passField) return false;
                  var s = window.getComputedStyle(i);
                  return s && s.display !== 'none' && s.visibility !== 'hidden';
                });
                if (userCandidates.length > 0) {
                  assignValue(userCandidates[0], userEmail);
                }
                assignValue(passField, userSecret);

                var submitBtn = form.querySelector('button[type="submit"], input[type="submit"], button:not([type="button"])');
                if (submitBtn) {
                  setTimeout(function() { submitBtn.click(); }, 180);
                } else if (passField.form && passField.form.submit) {
                  setTimeout(function() { passField.form.submit(); }, 180);
                }
                return true;
              } catch (e) {
                return false;
              }
            })($quotedEmail, $quotedPass);
        """.trimIndent()

        webView.evaluateJavascript(js) { raw ->
            onResult(raw == "true")
        }
    }

    data class ViewportReadChunk(
        val url: String = "",
        val title: String = "",
        val visibleText: String = "",
        val scrollTopPx: Int = 0,
        val maxScrollPx: Int = 0,
        val atBottom: Boolean = false
    )

    private val CLEAN_ADS_JS = """
        (function() {
          try {
            var hidden = 0;
            var selectors = [
              'ins.adsbygoogle',
              '[id*="ad-" i]',
              '[id^="ad_" i]',
              '[class*="adsbygoogle" i]',
              '[class*="ad-container" i]',
              '[class*="ad-banner" i]',
              '[class*="sponsored" i]',
              'iframe[src*="doubleclick"]',
              'iframe[src*="googlesyndication"]',
              'iframe[src*="adservice"]',
              '[class*="cookie-banner" i]',
              '[class*="consent-banner" i]'
            ];
            selectors.forEach(function(sel) {
              try {
                document.querySelectorAll(sel).forEach(function(el) {
                  var txt = (el.innerText || '').trim();
                  if (txt.length > 600 && !/adsbygoogle|iframe/i.test(el.tagName)) return;
                  if (el.style.display !== 'none') {
                    el.style.setProperty('display', 'none', 'important');
                    hidden++;
                  }
                });
              } catch(_) {}
            });
            // Hide obstructing fixed/sticky popup banners or backdrop overlays
            var vw = Math.max(window.innerWidth || 0, 1);
            var vh = Math.max(window.innerHeight || 0, 1);
            document.querySelectorAll('div, section, aside').forEach(function(el) {
              try {
                var st = window.getComputedStyle(el);
                if (!st || (st.position !== 'fixed' && st.position !== 'sticky')) return;
                var r = el.getBoundingClientRect();
                var idCls = ((el.id || '') + ' ' + (el.className || '')).toLowerCase();
                var isAdOrPopup = /(ad|ads|banner|popup|modal|subscribe|newsletter|cookie|promo|interstitial)/.test(idCls);
                var coversLargeArea = r.width >= vw * 0.7 && r.height >= vh * 0.14;
                if (isAdOrPopup && coversLargeArea && (el.innerText || '').length < 700) {
                  el.style.setProperty('display', 'none', 'important');
                  hidden++;
                }
              } catch(_) {}
            });
            return hidden;
          } catch (e) {
            return 0;
          }
        })();
    """.trimIndent()

    fun cleanAdsAndPopups(webView: WebView, onComplete: (Int) -> Unit = {}) {
        webView.evaluateJavascript(CLEAN_ADS_JS) { raw ->
            onComplete(raw?.toIntOrNull() ?: 0)
        }
    }

    private val EXTRACT_VIEWPORT_TEXT_JS = """
        (function() {
          try {
            var vh = Math.max(window.innerHeight || 0, document.documentElement.clientHeight || 0, 1);
            var vw = Math.max(window.innerWidth || 0, document.documentElement.clientWidth || 0, 1);
            var scrollTop = Math.round(window.scrollY || document.documentElement.scrollTop || 0);
            var docH = Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement.scrollHeight || 0);
            var maxScroll = Math.max(0, docH - vh);
            var atBottom = (scrollTop + vh) >= (docH - 28);

            var root = document.querySelector('article, main, [role="main"]') || document.body;
            if (!root) {
              return JSON.stringify({ url: window.location.href || '', title: document.title || '', visibleText: '', scrollTopPx: scrollTop, maxScrollPx: maxScroll, atBottom: true });
            }

            var blocks = Array.prototype.slice.call(root.querySelectorAll('h1, h2, h3, h4, p, li, blockquote, pre, td, th, figcaption'));
            if (blocks.length === 0) {
              blocks = Array.prototype.slice.call(root.querySelectorAll('div, span'));
            }

            var seen = new Set();
            var lines = [];
            var totalChars = 0;

            for (var i = 0; i < blocks.length && totalChars < 1600; i++) {
              var el = blocks[i];
              if (!el || el.closest('nav, header, footer, aside, [aria-hidden="true"], [class*="ad-"], [class*="ads"]')) continue;
              var st = window.getComputedStyle(el);
              if (!st || st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.1) continue;
              var r = el.getBoundingClientRect();
              if (r.width < 20 || r.height < 8) continue;
              if (r.bottom < 12 || r.top > (vh - 12)) continue;
              if (r.left > vw || r.right < 0) continue;

              var text = (el.innerText || '').replace(/\s+/g, ' ').trim();
              if (text.length < 3 || seen.has(text)) continue;
              seen.add(text);
              lines.push(text);
              totalChars += text.length + 1;
            }

            return JSON.stringify({
              url: window.location.href || '',
              title: document.title || '',
              visibleText: lines.join('\n').slice(0, 1600),
              scrollTopPx: scrollTop,
              maxScrollPx: maxScroll,
              atBottom: atBottom
            });
          } catch (e) {
            return JSON.stringify({ url: window.location.href || '', title: document.title || '', visibleText: '', scrollTopPx: 0, maxScrollPx: 0, atBottom: true });
          }
        })();
    """.trimIndent()

    fun extractVisibleViewportText(webView: WebView, onResult: (ViewportReadChunk) -> Unit) {
        cleanAdsAndPopups(webView) {
            webView.evaluateJavascript(EXTRACT_VIEWPORT_TEXT_JS) { raw ->
                onResult(parseViewportReadChunkJson(raw))
            }
        }
    }

    fun scrollViewportStep(
        webView: WebView,
        viewportFraction: Float = 0.82f,
        onResult: (ViewportReadChunk) -> Unit
    ) {
        val safeFraction = viewportFraction.coerceIn(0.35f, 0.95f)
        val js = """
            (function() {
              try {
                var vh = Math.max(window.innerHeight || 0, document.documentElement.clientHeight || 0, 1);
                var delta = Math.round(vh * $safeFraction);
                window.scrollBy({ top: delta, behavior: 'smooth' });
                return true;
              } catch (e) {
                return false;
              }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) {
            webView.postDelayed({
                extractVisibleViewportText(webView, onResult)
            }, 340L)
        }
    }

    internal fun parseViewportReadChunkJson(rawEvaluateResult: String?): ViewportReadChunk {
        if (rawEvaluateResult.isNullOrBlank() || rawEvaluateResult == "null") {
            return ViewportReadChunk()
        }
        return runCatching {
            val unquoted = if (rawEvaluateResult.startsWith("\"") && rawEvaluateResult.endsWith("\"")) {
                JSONObject("{\"v\":$rawEvaluateResult}").getString("v")
            } else {
                rawEvaluateResult
            }
            val json = JSONObject(unquoted)
            ViewportReadChunk(
                url = json.optString("url", ""),
                title = json.optString("title", ""),
                visibleText = json.optString("visibleText", ""),
                scrollTopPx = json.optInt("scrollTopPx", 0),
                maxScrollPx = json.optInt("maxScrollPx", 0),
                atBottom = json.optBoolean("atBottom", false)
            )
        }.getOrDefault(ViewportReadChunk())
    }
}
