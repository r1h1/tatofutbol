/* EnderTV · tv.js — navegación con mando (flechas, OK, Atrás) para Smart TV y Fire TV. Solo actúa en modo TV (html.tv).
   Navegación espacial: desde el elemento enfocado se salta al más cercano en la dirección pulsada. Atrás cierra el reproductor / las ventanas. */
(function (w) {
  "use strict";
  var root = document.documentElement;
  function isTV() { return /(^|\s)(tv|tvnav)(\s|$)/.test(root.className); }
  function visible(el) { return !!(el.offsetWidth || el.offsetHeight) && !el.hidden && !el.disabled; }
  function scope() {
    var ids = ["gate", "legal", "player"], i, m;
    for (i = 0; i < ids.length; i++) { m = document.getElementById(ids[i]); if (m && !m.hidden) return m; }
    return document;
  }
  function focusables(sc) {
    var list = sc.querySelectorAll('button, a[href], input, [tabindex="0"]'), out = [], i;
    for (i = 0; i < list.length; i++) if (visible(list[i]) && list[i].tabIndex >= 0) out.push(list[i]);
    return out;
  }
  function center(r) { return { x: r.left + r.width / 2, y: r.top + r.height / 2 }; }
  /** Deja el elemento enfocado a la vista, sin quedar tapado por la barra fija de abajo (Todos / En vivo / Canales / Noticias). */
  function reveal(el) {
    var bar = document.querySelector(".modes"), r = el.getBoundingClientRect(), vh = w.innerHeight || document.documentElement.clientHeight, low = vh, br;
    if (bar && !bar.contains(el)) { br = bar.getBoundingClientRect(); if (br.height && br.top > vh / 2) low = br.top; }
    var gap = Math.round(vh * 0.04);
    if (r.bottom > low - gap) w.scrollBy(0, r.bottom - (low - gap));
    else if (r.top < gap && !(bar && bar.contains(el))) w.scrollBy(0, r.top - gap);
  }
  function move(dir) {
    var sc = scope(), cur = document.activeElement, all = focusables(sc);
    if (!cur || cur === document.body || !sc.contains(cur)) { if (all[0]) { all[0].focus(); return true; } return false; }
    var a = cur.getBoundingClientRect(), ca = center(a), best = null, bd = 1e9, i, r, c, dx, dy, d, ok;
    for (i = 0; i < all.length; i++) {
      if (all[i] === cur) continue;
      r = all[i].getBoundingClientRect(); c = center(r); dx = c.x - ca.x; dy = c.y - ca.y;
      ok = dir === "left" ? dx < -2 && Math.abs(dy) < Math.abs(dx) * 3 + a.height : dir === "right" ? dx > 2 && Math.abs(dy) < Math.abs(dx) * 3 + a.height : dir === "up" ? dy < -2 && Math.abs(dx) < Math.abs(dy) * 3 + a.width : dy > 2 && Math.abs(dx) < Math.abs(dy) * 3 + a.width;
      if (!ok) continue;
      if ((dir === "left" || dir === "right") && !(r.top < a.bottom - 2 && r.bottom > a.top + 2)) continue;   // izquierda/derecha: solo en la misma fila (antes saltaba a «Noticias» de la barra de abajo)
      d = (dir === "left" || dir === "right") ? Math.abs(dx) + Math.abs(dy) * 2.5 : Math.abs(dy) + Math.abs(dx) * 2.5;
      // arriba/abajo: primero lo que está en la MISMA columna (se cruzan en horizontal), por cercanía del borde. Antes, desde la
      // primera fila «arriba» saltaba siempre al buscador y «Actualizar en vivo» no se podía elegir con el mando.
      if ((dir === "up" || dir === "down") && Math.min(a.right, r.right) - Math.max(a.left, r.left) > 4) d = (dir === "up" ? a.top - r.bottom : r.top - a.bottom) - 1e6;
      if (d < bd) { bd = d; best = all[i]; }
    }
    if (best) { best.focus(); try { best.scrollIntoView({ block: "nearest", inline: "nearest" }); } catch (e) { /* nada */ } reveal(best); return true; }
    return false;
  }
  function back() {
    var g = document.getElementById("gate");
    if (g && !g.hidden) return false;                    // el aviso legal obligatorio no se cierra con «Atrás»
    if (w.P && P.isOpen()) { P.close(); return true; }
    if (w.Legal && !document.getElementById("legal").hidden) { Legal.close(); return true; }
    var m = document.getElementById("sport-menu"); if (m && !m.hidden) { m.hidden = true; return true; }
    return false;
  }
  /* El sondeo en vivo (cada 20 s) repinta la lista, los días y la barra: el elemento enfocado desaparece y el foco cae al <body>
     (con el mando, «OK» ya no abría nada). Se recuerda qué estaba enfocado y se vuelve a enfocar su reemplazo. */
  var ATTRS = ["data-id", "data-d", "data-mode", "data-sport", "data-c", "data-i", "id"], last = null;
  function keyOf(el) {
    for (var i = 0; i < ATTRS.length; i++) { var v = el.getAttribute && el.getAttribute(ATTRS[i]); if (v) return "[" + ATTRS[i] + '="' + String(v).replace(/["\\]/g, "") + '"]'; }
    return null;
  }
  /* Ahorro de batería (2 dic 2026): el vigilante de 400 ms solo corre en modo TV, desde el primer foco recordado y con la página visible
     (antes despertaba 2,5 veces por segundo también en celulares y computadoras, donde no hace nada). */
  var keepT = null;
  function keepOn() { if (!keepT && last && !document.hidden) keepT = setInterval(keep, 400); }
  function keepOff() { if (keepT) { clearInterval(keepT); keepT = null; } }
  document.addEventListener("visibilitychange", function () { if (document.hidden) keepOff(); else keepOn(); });
  document.addEventListener("focusin", function (e) { if (isTV()) { var k = keyOf(e.target); if (k) { last = { k: k, tag: e.target.tagName }; keepOn(); } } }, true);
  function keep() {
    if (!isTV() || !last || document.hidden) return;
    var a = document.activeElement;
    if (a && a !== document.body && a !== root && root.contains(a)) return;
    var el = null, all, i; try { all = scope().querySelectorAll(last.tag + last.k); for (i = 0; i < all.length; i++) if (visible(all[i])) { el = all[i]; break; } } catch (e) { el = null; }   // «data-d» existe en la barra y en los chips: el visible
    if (!el) return;
    var y = w.pageYOffset; el.focus(); if (w.pageYOffset !== y) w.scrollTo(0, y);
  }

  w.TTV = { back: back, isTV: isTV };   // la app de Android TV llama TTV.back() con el botón Atrás del mando (Android no lo pasa a la página)
  document.addEventListener("keydown", function (e) {
    if (!isTV() || e.defaultPrevented || e.altKey || e.ctrlKey || e.metaKey) return;
    var k = e.keyCode, t = e.target, typing = t && (t.tagName === "INPUT" || t.isContentEditable);
    if (k === 10009 || k === 461 || k === 4 || (k === 8 && !typing)) { if (back()) e.preventDefault(); return; }   // Tizen · webOS · Android · retroceso
    if (typing && (k === 37 || k === 39)) return;
    var dir = k === 37 ? "left" : k === 39 ? "right" : k === 38 ? "up" : k === 40 ? "down" : "";
    if (dir && move(dir)) e.preventDefault();
  });
  w.addEventListener("load", function () { if (isTV()) setTimeout(function () { var m = document.querySelector(".mode.on"); if (m && (!document.activeElement || document.activeElement === document.body)) m.focus(); }, 900); });
})(window);
