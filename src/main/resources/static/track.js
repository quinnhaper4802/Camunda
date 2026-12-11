// The customer's tracking page: reads /track/{order}?t={token}; refreshes every 20 seconds until the order has ended.
"use strict";

const el = (id) => document.getElementById(id);
const when = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" });
const money = new Intl.NumberFormat(undefined, { style: "currency", currency: "EUR" });
const params = new URLSearchParams(location.search);
const order = params.get("order");
const token = params.get("t");

function fact(term, value) {
  if (value == null || value === "") return "";
  const dt = document.createElement("dt");
  dt.textContent = term;
  const dd = document.createElement("dd");
  dd.textContent = value;
  return [dt, dd];
}

function render(t) {
  el("tLoading").hidden = true;
  el("tOrder").hidden = false;
  el("tId").textContent = t.orderId;
  el("tPlaced").textContent = when.format(new Date(t.placedAt));
  el("tLabel").textContent = t.label;
  document.title = `${t.label} · ${t.orderId}`;
  el("tStages").classList.toggle("stopped", t.stage == null);
  [...el("tStages").children].forEach((li, i) => {
    li.classList.toggle("done", t.stage != null && i <= t.stage);
    li.classList.toggle("now", t.stage === i && !t.ended);
  });
  const facts = [
    fact("Total", t.total == null ? null : money.format(t.total)),
    fact("Shipping", [t.carrier, t.carrierService].filter(Boolean).join(" ") + (t.express ? " (express)" : "")),
    fact("Tracking number", t.trackingNumber),
    fact("Delivery", t.deliveryDays == null || t.stage === 3 || t.ended ? null : `about ${t.deliveryDays} day${t.deliveryDays === 1 ? "" : "s"} after shipping`),
    fact("Delivered", t.deliveredAt && t.stage === 3 ? when.format(new Date(t.deliveredAt)) : null),
    fact("Waiting for stock", t.waitingForStock ? (t.waitingUntil ? `until ${when.format(new Date(t.waitingUntil))} at the latest` : "yes") : null),
    fact("Country", t.country),
  ].filter(Boolean).flat();
  el("tFacts").replaceChildren(...facts);
  const items = t.updates.slice().reverse().map((u) => {
    const li = document.createElement("li");
    const time = document.createElement("time");
    time.dateTime = u.at;
    time.textContent = when.format(new Date(u.at));
    const p = document.createElement("p");
    p.textContent = u.text;
    li.append(time, p);
    return li;
  });
  if (!items.length) {
    const li = document.createElement("li");
    li.className = "muted";
    li.textContent = "Nothing yet.";
    items.push(li);
  }
  el("tUpdates").replaceChildren(...items);
  el("tUpdated").textContent = t.ended ? "" : "This page updates by itself.";
  if (!t.ended) setTimeout(load, 20000);
}

function load() {
  if (!order || !token) { el("tLoading").hidden = true; el("tError").hidden = false; return; }
  fetch(`/track/${encodeURIComponent(order)}?t=${encodeURIComponent(token)}`, { headers: { Accept: "application/json" } })
    .then((r) => (r.ok ? r.json() : Promise.reject(r.status)))
    .then(render)
    .catch(() => { el("tLoading").hidden = true; el("tOrder").hidden = true; el("tError").hidden = false; });
}

load();
