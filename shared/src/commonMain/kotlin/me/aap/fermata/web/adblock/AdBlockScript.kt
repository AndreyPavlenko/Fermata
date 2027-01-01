package me.aap.fermata.web.adblock

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Set on the window by [adBlockScript] once eval ran the scriptlets. */
private const val SCRIPTLETS = "window[Symbol.for('fermata.scriptlets')]"

/**
 * The scriptlets of the page [rules] JSON as a script for the engine, for the pages whose CSP blocks eval: it is
 * a no-op if [adBlockScript] already ran them.
 */
fun scriptlets(rules: String): String? = (Json.parseToJsonElement(rules) as? JsonObject)
	?.get("injected_script")
	?.jsonPrimitive
	?.contentOrNull
	?.takeIf { it.isNotEmpty() }
	?.let { "if (!$SCRIPTLETS) (() => { const scriptletGlobals = {};\n$it\n})();" }

/** Applies page rules in a document before its scripts. [rules] is a JS expression: the rules, null, or a Promise of them. */
fun adBlockScript(rules: String) =
	"""
	(() => {
		const hide = s => s + '{display:none!important}';
		const sheet = new CSSStyleSheet();
		const add = rs => {
			rs.forEach(r => { try { sheet.insertRule(r, sheet.cssRules.length); } catch { } });
		};
		const procedural = json => {
			try {
				const { selector: s, action: a } = JSON.parse(json);
				if (s.length !== 1 || s[0].type !== 'css-selector') return null;
				if (!a || a.type === 'remove') return hide(s[0].arg);
				return a.type === 'style' ? s[0].arg + '{' + a.arg + '}' : null;
			} catch { return null; }
		};
		const observe = exceptions => {
			const seen = new Set();
			let classes = [], ids = [], timer = 0;
			const flush = () => {
				timer = 0;
				const request = JSON.stringify({ classes, ids, exceptions });
				classes = [];
				ids = [];
				__fermata.call('adblock.hidden', request).then(r => r && add(r.map(hide))).catch(() => { });
			};
			const visit = e => {
				e.classList?.forEach(c => { if (!seen.has('.' + c)) { seen.add('.' + c); classes.push(c); } });
				if (e.id && !seen.has('#' + e.id)) { seen.add('#' + e.id); ids.push(e.id); }
			};
			new MutationObserver(ms => {
				for (const m of ms) {
					if (m.type === 'attributes') visit(m.target);
					else for (const n of m.addedNodes) if (n.nodeType === 1) {
						visit(n);
						n.querySelectorAll('[class],[id]').forEach(visit);
					}
				}
				if (!timer && (classes.length || ids.length)) timer = setTimeout(flush, 50);
			}).observe(document, { childList: true, subtree: true, attributes: true, attributeFilter: ['class', 'id'] });
		};
		const apply = d => {
			if (!d) return;
			// Before the page scripts. A strict CSP blocks eval: then the engine runs them, in the top frame only.
			if (d.injected_script) try { (0, eval)('(() => { const scriptletGlobals = {};\n' + d.injected_script + '\n})()'); $SCRIPTLETS = true; } catch (e) { $SCRIPTLETS = !(e instanceof EvalError); console.warn('Scriptlets failed', e); }
			document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];
			add(d.hide_selectors.map(hide).concat(d.procedural_actions.map(procedural).filter(Boolean)));
			if (!d.generichide && window.__fermata) observe(d.exceptions);
		};
		try {
			const r = $rules;
			r?.then ? r.then(apply).catch(() => { }) : apply(r);
		} catch (e) { console.warn('Ad block rules failed', e); }
	})();
	""".trimIndent()
