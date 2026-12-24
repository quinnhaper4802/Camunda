// Order desk: a small dashboard on top of this app's REST API (/orders, /inventory, /recalls, /returns, /promo-codes, /gift-cards, /subscriptions).
// No framework and no build step. The browser handles the login (HTTP Basic) and sends it
// with every request to this origin, so fetch() needs no credentials here.
"use strict";

// ---------- Theme: auto (follows the system), light or dark; kept in this browser ----------

const THEMES = { auto: ["◐", "Theme: like your system setting. Click for light. Your choice is kept in this browser"], light: ["☀", "Theme: light. Click for dark. Your choice is kept in this browser"], dark: ["☾", "Theme: dark. Click to follow your system setting again. Your choice is kept in this browser"] };

function applyTheme(theme) {
  if (theme === "light" || theme === "dark") document.documentElement.dataset.theme = theme;
  else delete document.documentElement.dataset.theme;
  const [icon, title] = THEMES[THEMES[theme] ? theme : "auto"];
  const btn = document.getElementById("themeBtn");
  if (btn) { btn.textContent = icon; btn.title = title; }
}

function nextTheme() {
  const order = ["auto", "light", "dark"];
  const now = localStorage.getItem("theme") || "auto";
  const next = order[(order.indexOf(now) + 1) % order.length];
  if (next === "auto") localStorage.removeItem("theme"); else localStorage.setItem("theme", next);
  applyTheme(next);
}

applyTheme(localStorage.getItem("theme") || "auto");

const REFRESH_MS = 3000;
const ORDER_LIMIT = 200; // the list shows the latest orders; the tiles count all of them
const FINAL = new Set(["COMPLETED", "CANCELLED_NO_STOCK", "REJECTED", "PAYMENT_FAILED", "CANCELLED"]);
const FAILED = new Set(["CANCELLED_NO_STOCK", "REJECTED", "PAYMENT_FAILED", "CANCELLED"]);
const STATUS = {
  RECEIVED: { label: "Received", tone: "" },
  PAID: { label: "Paid", tone: "info" },
  SHIPPED: { label: "Shipped", tone: "info" },
  DELAYED: { label: "Delayed", tone: "warn" },
  COMPLETED: { label: "Completed", tone: "ok" },
  CANCELLED_NO_STOCK: { label: "No stock", tone: "bad" },
  REJECTED: { label: "Rejected", tone: "bad" },
  PAYMENT_FAILED: { label: "Payment failed", tone: "bad" },
  CANCELLED: { label: "Cancelled", tone: "" },
};
const AI_TONE = { APPROVE: "ok", REJECT: "bad", REVIEW: "warn", UNAVAILABLE: "" };
const PRODUCT_STATUS = {
  OK: { label: "In stock", tone: "ok" },
  LOW: { label: "Low", tone: "warn" },
  OUT_OF_STOCK: { label: "Out of stock", tone: "bad" },
  RESTOCKING: { label: "Restocking", tone: "info" },
  DISCONTINUED: { label: "Discontinued", tone: "" },
  RECALLED: { label: "Recalled", tone: "bad" },
};
const RECALL_STATUS = {
  IN_PROGRESS: { label: "In progress", tone: "info" },
  COMPLETED: { label: "Completed", tone: "ok" },
};
const RFQ_STATUS = {
  OPEN: { label: "Asking suppliers", tone: "info" },
  CLOSED: { label: "Choosing", tone: "info" },
  ORDERED: { label: "Ordered", tone: "ok" },
  NO_QUOTE: { label: "No quote", tone: "bad" },
};
const QUOTE_STATUS = {
  REQUESTED: { label: "Waiting", tone: "" },
  ANSWERED: { label: "Answered", tone: "info" },
  ACCEPTED: { label: "Chosen", tone: "ok" },
  NOT_CHOSEN: { label: "Not chosen", tone: "" },
  NO_ANSWER: { label: "No answer", tone: "warn" },
  LATE: { label: "Too late", tone: "warn" },
};
const RESERVATION_STATUS = {
  RESERVED: { label: "Reserved", tone: "info" },
  COMMITTED: { label: "Shipped", tone: "ok" },
  RELEASED: { label: "Released", tone: "" },
  UNAVAILABLE: { label: "Unavailable", tone: "bad" },
};
const RETURN_STATUS = {
  REQUESTED: { label: "Requested", tone: "" },
  AWAITING_ITEM: { label: "Awaiting item", tone: "info" },
  INSPECTING: { label: "Inspecting", tone: "warn" },
  REFUNDED: { label: "Refunded", tone: "ok" },
  REJECTED: { label: "Rejected", tone: "bad" },
  EXPIRED: { label: "Expired", tone: "" },
};
const RETURN_FINAL = new Set(["REFUNDED", "REJECTED", "EXPIRED"]);
const REASONS = {
  CHANGED_MIND: "Changed mind",
  DAMAGED: "Arrived damaged",
  WRONG_ITEM: "Wrong item",
  NOT_AS_DESCRIBED: "Not as described",
  OTHER: "Other",
  PRODUCT_RECALL: "Product recall (free)",
};
const CONDITIONS = { AS_NEW: "As new", USED: "Used", DAMAGED: "Damaged" };
const INSPECT_STEP = "UserTask_InspectReturn";

// Support cases (ad-hoc sub-process)
const CASE_STATUS = {
  OPEN: { label: "Open", tone: "info" },
  CLOSING: { label: "Closing", tone: "warn" },
  CLOSED: { label: "Closed", tone: "ok" },
};
const STEP_STATUS = {
  REQUESTED: { label: "Running", tone: "info" },
  DONE: { label: "Done", tone: "ok" },
  REFUSED: { label: "Refused", tone: "bad" },
  CANCELLED: { label: "Cancelled", tone: "" },
};
const TOPICS = {
  DAMAGED_ITEM: "Damaged item", LATE_DELIVERY: "Late delivery", WRONG_ITEM: "Wrong item", BILLING: "Billing", OTHER: "Other",
};
const STEP_KINDS = {
  REFUND: "Refund", REPLACEMENT: "Replacement", GIFT_CARD: "Goodwill gift card", CALLBACK: "Call back", CLOSE: "Close case",
};
const CALL_STEP = "Task_CallCustomer";

// Operator repairs (process instance modification and migration)
const REPAIR_LABEL = {
  RETRY_SHIPPING: "Retried shipping", SHIP_MANUALLY: "Shipped by hand", RERUN_AI_REVIEW: "Re-ran AI review",
  MOVE_TO_LATEST: "Moved to newest version", MIGRATED: "Migrated",
};
const REPAIR_CONFIRM = {
  RETRY_SHIPPING: "Retry \"Ship order\"? The outage flag is turned off, the job gets 3 retries and the incident is resolved.",
  SHIP_MANUALLY: "Skip \"Ship order\" and enter a tracking number by hand? The order goes straight to waiting for delivery.",
  RERUN_AI_REVIEW: "Close the open approval and run the AI risk review again? The approval opens again afterwards.",
  MOVE_TO_LATEST: "Move this order to the newest order-process version? If Camunda can't map where it is, nothing changes.",
};
const MIGRATION_BATCH = 25;
const CODE_STATUS = {
  ACTIVE: { label: "Active", tone: "ok" },
  INACTIVE: { label: "Inactive", tone: "" },
  EXPIRED: { label: "Expired", tone: "" },
  USED_UP: { label: "Used up", tone: "warn" },
};
const SUBSCRIPTION_STATUS = {
  ACTIVE: { label: "Active", tone: "ok" },
  PAUSED: { label: "Paused", tone: "warn" },
  COMPLETED: { label: "Completed", tone: "info" },
  CANCELLED: { label: "Cancelled", tone: "" },
  STOPPED: { label: "Stopped", tone: "bad" },
};
const SUBSCRIPTION_FINAL = new Set(["COMPLETED", "CANCELLED", "STOPPED"]);
const PENDING_LABEL = { SKIP: "Skip requested", PAUSE: "Pause requested", RESUME: "Resume requested", CANCEL: "Cancel requested" };
const APPROVAL_STEP = "UserTask_ApproveOrder";
const DELIVERY_STEP = "ReceiveTask_AwaitDelivery";

const PRESETS = {
  happy: { amount: 250, items: [["SKU-1", 2]] },
  multi: { amount: 420, items: [["SKU-1", 2], ["SKU-2", 1], ["SKU-3", 5]] },
  oos: { amount: 100, items: [["SKU-1", 1], ["OOS-9", 1]] },
  approval: { amount: 5000, items: [["SKU-7", 1]] },
  vip: { amount: 5000, tier: "VIP", items: [["SKU-7", 1]] },
  declined: { amount: 80, paymentMethod: "DECLINED-CARD", items: [["SKU-1", 1]] },
  outage: { amount: 60, outage: true, items: [["SKU-1", 1]] },
  promo: { amount: 120, promoCode: "SAVE20", items: [["SKU-1", 1]] },
  bundle: { amount: 180, items: [["SKU-2", 5]] },
  // Fraud checks: a disposable address is one red flag (approval), a blocklisted domain blocks the order
  suspicious: { amount: 120, email: "sam@mailinator.com", items: [["SKU-1", 1]] },
  blocked: { amount: 800, email: "sam@blocked.test", items: [["SKU-1", 1]] },
};
const PRESET_EMAILS = new Set(Object.values(PRESETS).map((p) => p.email).filter(Boolean));
const FRAUD_CHECK_LABEL = { EMAIL: "E-mail", VELOCITY: "Velocity", GIFT_CARD: "Gift card" };

const state = {
  orders: [], stats: null, products: [], returns: [], codes: [], recalls: [], subscriptions: [], giftCards: [], recallSku: null, editingCode: null, view: "orders", filter: "all", search: "", tag: "", tagged: [], tags: {},
  selectedId: null, detail: null, returnId: null, returnDetail: null, cases: [], caseId: null, caseDetail: null,
  repair: null, ops: null, opsLog: [], opsResult: null,
  hmProcess: "order-process", hmWindow: "RUNNING", heat: null, hmDiagram: null, hmStep: null, hmZoom: null,
  config: null, busy: false, editingSku: null, stockReports: null, reportExpanded: false,
};

const $ = (id) => document.getElementById(id);
const eur = new Intl.NumberFormat("en", { style: "currency", currency: "EUR" });
const usd = new Intl.NumberFormat("en", { style: "currency", currency: "USD" });
const relative = new Intl.RelativeTimeFormat("en", { numeric: "auto" });
const dateTime = new Intl.DateTimeFormat("en", { dateStyle: "medium", timeStyle: "short" });

function escapeHtml(value) {
  return String(value ?? "").replace(/[&<>"']/g, (c) =>
    ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
}

function ago(iso) {
  if (!iso) return "";
  const seconds = Math.round((new Date(iso) - Date.now()) / 1000);
  const abs = Math.abs(seconds);
  if (abs < 60) return relative.format(seconds, "second");
  if (abs < 3600) return relative.format(Math.round(seconds / 60), "minute");
  if (abs < 86400) return relative.format(Math.round(seconds / 3600), "hour");
  return relative.format(Math.round(seconds / 86400), "day");
}

function badge(status, map = STATUS) {
  const s = map[status] || { label: status, tone: "" };
  return `<span class="badge ${s.tone}">${escapeHtml(s.label)}</span>`;
}

function toast(message, isError = false) {
  const el = document.createElement("div");
  el.className = "toast" + (isError ? " error" : "");
  el.textContent = message;
  $("toasts").appendChild(el);
  setTimeout(() => el.remove(), isError ? 7000 : 3500);
}

// ---------- API ----------

async function api(path, options = {}) {
  const init = { method: options.method || "GET", headers: { Accept: "application/json" } };
  if (options.body !== undefined) {
    init.headers["Content-Type"] = "application/json";
    init.body = JSON.stringify(options.body);
  }
  if (options.csv) {
    init.headers["Content-Type"] = "text/csv";
    init.body = options.csv;
  }
  // Resolve against location.origin, not the page URL: if the page was opened as
  // http://user:pass@host/, Chrome refuses relative fetch URLs that inherit those credentials.
  const response = await fetch(new URL(path, location.origin), init);
  const text = await response.text();
  const data = text ? JSON.parse(text) : null;
  if (!response.ok) {
    const error = new Error((data && (data.detail || data.title)) || `HTTP ${response.status}`);
    error.status = response.status;
    error.data = data;
    throw error;
  }
  return data;
}

function setLive(ok, text) {
  $("live").className = "live " + (ok ? "on" : "off");
  $("liveText").textContent = text;
}

async function refresh() {
  if (state.busy) return;
  state.busy = true;
  try {
    [state.orders, state.stats, state.products, state.returns, state.codes, state.recalls, state.subscriptions,
      state.giftCards, state.quotes, state.stockReports, state.cases] = await Promise.all(
      [api(`/orders?limit=${ORDER_LIMIT}`), api("/orders/stats"), api("/inventory"), api("/returns?limit=200"),
        api("/promo-codes"), api("/recalls"), api("/subscriptions"), api("/gift-cards"), api("/quotes?limit=20"),
        api("/stock-reports"), api("/support-cases?limit=200")]);
    renderTiles();
    renderTable();
    if (state.orders.map((o) => o.orderId).join() !== state.noteIds) { loadNoteCounts(); loadTags(); }
    if (state.tag) loadTagged();
    renderInventory();
    renderQuotes();
    renderStockReport();
    renderRecalls();
    renderReturns();
    renderCodes();
    renderSubscriptions();
    renderGiftCards();
    renderCases();
    const repairFor = state.selectedId;
    const [detail, returnDetail, caseDetail, repair] = await Promise.all([
      state.selectedId ? api(`/orders/${encodeURIComponent(state.selectedId)}`) : null,
      state.returnId ? api(`/returns/${encodeURIComponent(state.returnId)}`) : null,
      state.caseId ? api(`/support-cases/${encodeURIComponent(state.caseId)}`) : null,
      state.selectedId ? api(`/orders/${encodeURIComponent(state.selectedId)}/repair`).catch(() => null) : null,
    ]);
    if (repair && repairFor === state.selectedId) { state.repair = repair; renderRepair(); }
    if (caseDetail && caseDetail.case.caseId === state.caseId) { state.caseDetail = caseDetail; renderCaseDetail(); }
    if (detail && detail.order.orderId === state.selectedId) { state.detail = detail; renderDetail(); }
    if (returnDetail && returnDetail.return.returnId === state.returnId) { state.returnDetail = returnDetail; renderReturnDetail(); }
    setLive(true, "Live · updated " + new Date().toLocaleTimeString());
  } catch (e) {
    setLive(false, e.status === 401 ? "Login needed: reload the page" : "App not reachable");
  } finally {
    state.busy = false;
  }
}

// ---------- Orders list ----------

/** On back-order: the order waits for out-of-stock items to be restocked (or for its deadline). */
function waitingForStock(order) {
  return (order.backorderSkus || []).length > 0 && !FINAL.has(order.status);
}

function groupOf(status) {
  if (status === "COMPLETED") return "completed";
  if (FAILED.has(status)) return "failed";
  return "running";
}

function renderTiles() {
  // Totals over all orders come from the database (GET /orders/stats), not from the loaded list
  const s = state.stats;
  $("tileTotal").textContent = s.total;
  $("tileRunning").textContent = s.running;
  $("tileCompleted").textContent = s.completed;
  $("tileFailed").textContent = s.failed;
  $("tileRevenue").textContent = eur.format(s.revenue);
  $("tileLowStockValue").textContent = state.products.filter((p) => p.status === "LOW" || p.status === "OUT_OF_STOCK" || p.status === "RESTOCKING").length;
  $("tileReturnsValue").textContent = state.returns.filter((r) => !RETURN_FINAL.has(r.status)).length;
}

// ---------- Views ----------

function showView(view) {
  state.view = view;
  document.querySelectorAll(".view-tab").forEach((t) => {
    const active = t.dataset.view === view;
    t.classList.toggle("active", active);
    t.setAttribute("aria-selected", String(active));
  });
  $("viewOrders").hidden = view !== "orders";
  $("viewInventory").hidden = view !== "inventory";
  $("viewReturns").hidden = view !== "returns";
  $("viewPromotions").hidden = view !== "promotions";
  $("viewSubscriptions").hidden = view !== "subscriptions";
  $("viewSupport").hidden = view !== "support";
  $("viewOps").hidden = view !== "ops";
  $("viewTasks").hidden = view !== "tasks";
  $("viewHeatmap").hidden = view !== "heatmap";
  $("viewDecisions").hidden = view !== "decisions";
  if (view === "ops") loadOps();
  if (view === "tasks") { loadTasks(); loadApprovals(); loadTaskTimes(); }
  if (view === "inventory") { loadStockCounts(); loadDemand(); loadScorecard(); loadWaitlist(); }
  if (view === "support") loadFeedback();
  if (view === "returns") loadReturnsReport();
  if (view === "heatmap") loadHeatmap(false);
  if (view === "decisions") loadDecisions();
}

/** "Total paid" only once it was paid (card and/or gift card); an order that ended before that paid nothing. */
function amountLabel(order) {
  if (order.total == null) return "Amount";
  const giftCardKept = order.giftCardAmount > 0 && !FAILED.has(order.status);
  if (order.transactionId || giftCardKept) return order.refundId ? "Total paid (refunded)" : "Total paid";
  return FINAL.has(order.status) ? "Total (not charged)" : "Total";
}

/** What the customer pays: the total after discounts, or the amount if not priced yet. */
function toPay(order) {
  return order.total != null ? order.total : order.amount;
}

// ---------- Inventory ----------

function renderInventory() {
  $("productRows").innerHTML = state.products.map((p) => {
    const recalled = p.status === "RECALLED";
    const canRestock = p.reorderQuantity > 0 && !p.restockRequested && !recalled;
    const waiting = state.orders.filter((o) => waitingForStock(o) && o.backorderSkus.includes(p.sku)).length;
    return `
    <tr>
      <td><span class="order-id">${escapeHtml(p.sku)}</span></td>
      <td>${escapeHtml(p.name)}</td>
      <td class="num">${escapeHtml(p.stock)}${p.quarantined > 0 ? `<span class="sub">${escapeHtml(p.quarantined)} quarantined</span>` : ""}</td>
      <td class="num">${escapeHtml(p.reserved)}</td>
      <td class="num">${escapeHtml(p.reorderLevel)}</td>
      <td class="num">${p.reorderQuantity > 0 ? escapeHtml(p.reorderQuantity) : "–"}</td>
      <td>${badge(p.status, PRODUCT_STATUS)}${waiting ? `<span class="sub">${waiting} order${waiting === 1 ? "" : "s"} waiting</span>` : ""}</td>
      <td><div class="row-actions">
        <button type="button" data-restock="${escapeHtml(p.sku)}" ${canRestock ? "" : "disabled"}
          title="${canRestock ? "Start the restock process now" : recalled ? "Recalled" : p.restockRequested ? "A restock is already running" : "Discontinued"}">Restock</button>
        <button type="button" data-edit="${escapeHtml(p.sku)}">Edit</button>
        <button type="button" data-history="${escapeHtml(p.sku)}" title="Every change of this product's stock, and why">History</button>
        <button type="button" class="danger-outline" data-recall="${escapeHtml(p.sku)}" ${recalled ? "disabled" : ""}
          title="${recalled ? "Already recalled" : "Recall this product: stop its running orders, free returns for delivered ones"}">Recall</button>
      </div></td>
    </tr>`;
  }).join("");

  // SKU suggestions in the new-order form
  $("skuList").innerHTML = state.products
    .filter((p) => p.status !== "DISCONTINUED" && p.status !== "RECALLED")
    .map((p) => `<option value="${escapeHtml(p.sku)}" label="${escapeHtml(`${p.name} (${p.stock} in stock)`)}"></option>`)
    .join("");
}

// ---------- Stock report (timer start event) ----------

const REPORT_KINDS = {
  OUT_OF_STOCK: { label: "Out of stock", tone: "bad" },
  LOW_NOT_REORDERED: { label: "Low, not reordered", tone: "warn" },
  LOW_REORDERING: { label: "Low, restock running", tone: "info" },
  SLOW_MOVER: { label: "Not selling", tone: "" },
};
const REPORT_LINES_SHOWN = 8;

function reportTrigger(r) {
  return r.trigger === "request" ? `requested${r.requestedBy ? " by " + r.requestedBy : ""}` : "on schedule";
}

function renderStockReport() {
  const data = state.stockReports || { reports: [] };
  const [latest, ...earlier] = data.reports;
  $("stockReportEmpty").hidden = !!latest;
  $("stockReportBody").hidden = !latest;
  if (!latest) return;

  const lastScheduled = data.reports.find((r) => r.trigger === "schedule");
  const next = lastScheduled ? new Date(new Date(lastScheduled.createdAt).getTime() + 5 * 60000) : null;
  $("stockReportSummary").innerHTML = `<strong>${escapeHtml(latest.reportId)}</strong> · ${escapeHtml(ago(latest.createdAt))}, `
    + `${escapeHtml(reportTrigger(latest))} · ${latest.products} products · `
    + (latest.findings === 0 ? "nothing to report (ended at “All fine”)"
      : `${latest.findings} finding${latest.findings === 1 ? "" : "s"}, ${latest.notifiedAt ? "sent to purchasing" : "being sent to purchasing…"}`)
    + (next && next > Date.now() ? ` · next scheduled run ${escapeHtml(ago(next.toISOString()))}` : "");

  const counts = {};
  latest.lines.forEach((l) => { counts[l.kind] = (counts[l.kind] || 0) + 1; });
  $("stockReportCounts").innerHTML = Object.entries(REPORT_KINDS).filter(([kind]) => counts[kind])
    .map(([kind, k]) => `<span class="badge ${k.tone}">${escapeHtml(k.label)}: ${counts[kind]}</span>`).join(" ");

  const shown = state.reportExpanded ? latest.lines : latest.lines.slice(0, REPORT_LINES_SHOWN);
  $("stockReportLines").innerHTML = shown.map((l) =>
    `<li><span class="order-id">${escapeHtml(l.sku)}</span> ${escapeHtml(l.text)}</li>`).join("");
  const hiddenCount = latest.lines.length - REPORT_LINES_SHOWN;
  $("stockReportMore").hidden = hiddenCount <= 0;
  $("stockReportMore").textContent = state.reportExpanded ? "Show fewer" : `Show ${hiddenCount} more`;

  $("stockReportHistory").textContent = earlier.length === 0 ? ""
    : "Earlier: " + earlier.slice(0, 5).map((r) =>
      `${ago(r.createdAt)} (${reportTrigger(r)}, ${r.findings} finding${r.findings === 1 ? "" : "s"})`).join(" · ");
}

function runStockReport() {
  runAction($("runStockReport"), "Starting…", () => api("/stock-reports", { method: "POST" }),
    "Stock report started: a new stock-report instance runs now");
}

function renderQuotes() {
  const rfqs = state.quotes || [];
  $("quotesEmpty").hidden = rfqs.length > 0;
  $("quotesTable").hidden = rfqs.length === 0;
  $("quoteRows").innerHTML = rfqs.map((r) => {
    const quotes = r.quotes.map((q) => `<div><span class="supplier">${escapeHtml(q.supplierName)}</span> ${badge(q.status, QUOTE_STATUS)}${q.total != null
      ? ` <span class="muted">${eur.format(q.total)} · ${escapeHtml(formatInterval(`PT${q.leadTimeSeconds}S`))}</span>` : ""}</div>`).join("");
    const decision = r.strategy
      ? `${r.strategy === "FASTEST" ? "Fastest" : "Cheapest"}<span class="sub">${escapeHtml(r.reason)}</span>` : `<span class="muted">–</span>`;
    return `
    <tr>
      <td><span class="order-id">${escapeHtml(r.rfqId)}</span><span class="sub" title="${escapeHtml(r.createdAt)}">${escapeHtml(ago(r.createdAt))}</span></td>
      <td><span class="order-id">${escapeHtml(r.sku)}</span><span class="sub">× ${escapeHtml(r.quantity)}, ${escapeHtml(r.quotesNeeded)} quotes enough</span></td>
      <td>${quotes}</td>
      <td>${decision}</td>
      <td>${r.purchaseOrderId ? `<span class="order-id">${escapeHtml(r.purchaseOrderId)}</span><span class="sub">${escapeHtml(r.chosenSupplier)}</span>` : `<span class="muted">–</span>`}</td>
      <td>${badge(r.status, RFQ_STATUS)}</td>
    </tr>`;
  }).join("");
}

function renderRecalls() {
  const recalls = state.recalls || [];
  $("recallsEmpty").hidden = recalls.length > 0;
  $("recallsTable").hidden = recalls.length === 0;
  const orderLink = (id) => `<button type="button" class="link" data-order="${escapeHtml(id)}">${escapeHtml(id)}</button>`;
  $("recallRows").innerHTML = recalls.map((r) => {
    const stopped = r.stoppedOrders.length ? r.stoppedOrders.map(orderLink).join(" ") : `<span class="muted">none</span>`;
    const notices = r.notices.length
      ? r.notices.map((n) => `<div>${orderLink(n.orderId)} → ${n.returnId
        ? `<button type="button" class="link" data-return="${escapeHtml(n.returnId)}">${escapeHtml(n.returnId)}</button> ${badge(n.returnStatus, RETURN_STATUS)}`
        : `<span class="muted">notice only (order already has a return)</span>`}</div>`).join("")
      : `<span class="muted">${r.deliveredOrders == null ? "looking…" : "none delivered"}</span>`;
    return `
    <tr>
      <td><span class="order-id">${escapeHtml(r.recallId)}</span><span class="sub" title="${escapeHtml(r.createdAt)}">${escapeHtml(ago(r.createdAt))}</span></td>
      <td><span class="order-id">${escapeHtml(r.sku)}</span><span class="sub">${escapeHtml(r.productName)}</span></td>
      <td>${escapeHtml(r.reason)}</td>
      <td class="num">${r.quarantinedUnits == null ? "…" : escapeHtml(r.quarantinedUnits)}</td>
      <td>${stopped}</td>
      <td>${notices}</td>
      <td>${badge(r.status, RECALL_STATUS)}</td>
    </tr>`;
  }).join("");
}

function openRecallDialog(sku) {
  const product = state.products.find((p) => p.sku === sku);
  if (!product) return;
  state.recallSku = sku;
  const form = $("recallForm");
  form.reason.value = "";
  const running = state.orders.filter((o) => !FINAL.has(o.status)).length;
  $("recallDialogTitle").textContent = `Recall ${product.sku}`;
  $("recallDialogInfo").textContent = `${product.name} · ${product.stock} on the shelf, ${product.reserved} reserved by running orders · ${running} orders running in total`;
  $("recallErrors").hidden = true;
  $("recallDialog").showModal();
  form.reason.focus();
}

async function submitRecall(event) {
  event.preventDefault();
  const sku = state.recallSku;
  const reason = $("recallForm").reason.value.trim();
  if (!reason) { showErrors("recallErrors", ["Reason: required (customers see it)"]); return; }
  $("submitRecall").disabled = true;
  try {
    const recall = await api(`/inventory/${encodeURIComponent(sku)}/recall`, { method: "POST", body: { reason } });
    $("recallDialog").close();
    toast(`${sku} recalled (${recall.recallId}): stopping running orders and notifying customers`);
    refresh();
  } catch (e) {
    showErrors("recallErrors", e.data && e.data.errors
      ? Object.entries(e.data.errors).map(([f, m]) => `${f}: ${m}`) : [e.message]);
  } finally {
    $("submitRecall").disabled = false;
  }
}

function openProductDialog(sku) {
  const form = $("productForm");
  const product = state.products.find((p) => p.sku === sku);
  state.editingSku = product ? product.sku : null;
  $("productDialogTitle").textContent = product ? `Edit ${product.sku}` : "Add product";
  form.sku.value = product ? product.sku : "";
  form.sku.readOnly = !!product;
  form.name.value = product ? product.name : "";
  form.stock.value = product ? product.stock : 50;
  form.reorderLevel.value = product ? product.reorderLevel : 10;
  form.reorderQuantity.value = product ? product.reorderQuantity : 40;
  const recalled = !!product && product.status === "RECALLED";
  [form.stock, form.reorderLevel, form.reorderQuantity].forEach((input) => { input.readOnly = recalled; });
  $("productNote").hidden = recalled;
  $("productRecalledNote").hidden = !recalled;
  $("productErrors").hidden = true;
  $("productDialog").showModal();
  (recalled ? form.name : product ? form.stock : form.sku).focus();
}

async function saveProduct(event) {
  event.preventDefault();
  const form = $("productForm");
  const sku = form.sku.value.trim();
  const errors = [];
  if (!/^[A-Za-z0-9][A-Za-z0-9-]{0,63}$/.test(sku)) errors.push("SKU: letters, digits and dashes only");
  if (!form.name.value.trim()) errors.push("Name: required");
  if (errors.length) { showErrors("productErrors", errors); return; }
  const body = {
    name: form.name.value.trim(),
    stock: Number(form.stock.value),
    reorderLevel: Number(form.reorderLevel.value),
    reorderQuantity: Number(form.reorderQuantity.value),
  };
  $("saveProduct").disabled = true;
  try {
    await api(`/inventory/${encodeURIComponent(sku)}`, { method: "PUT", body });
    $("productDialog").close();
    toast(`${sku} saved`);
    refresh();
  } catch (e) {
    showErrors("productErrors", e.data && e.data.errors
      ? Object.entries(e.data.errors).map(([f, m]) => `${f}: ${m}`) : [e.message]);
  } finally {
    $("saveProduct").disabled = false;
  }
}

// ---------- Orders: CSV export ----------

// --- Quick search (Ctrl+K) ---

const QUICK_KIND = { ORDER: "Order", RETURN: "Return", CASE: "Support case", SUBSCRIPTION: "Subscription", RECALL: "Recall",
  CUSTOMER: "Customer", PRODUCT: "Product", PROMO_CODE: "Promo code", GIFT_CARD: "Gift card" };
const QUICK_HELP = "↑ ↓ to choose, Enter to open. A process instance key from Operate finds its order, also the key of a shipping instance.";

function openQuick() {
  if (document.querySelector("dialog[open]")) return; // never over a form somebody is filling in
  $("quickInput").value = "";
  renderQuick([], QUICK_HELP);
  $("quickDialog").showModal();
  $("quickInput").focus();
}

async function runQuick() {
  const q = $("quickInput").value.trim();
  const ask = state.quickAsk = {}; // an older answer must not replace a newer one
  if (q.length < 2) { renderQuick([], QUICK_HELP); return; }
  try {
    const hits = await api(`/search?q=${encodeURIComponent(q)}`);
    if (state.quickAsk === ask) renderQuick(hits, hits.length ? QUICK_HELP : "Nothing found.");
  } catch (e) {
    if (state.quickAsk === ask) renderQuick([], e.message);
  }
}

function renderQuick(hits, note) {
  state.quickHits = hits;
  $("quickHits").innerHTML = hits.map((h, i) => {
    const status = h.status ? badge(h.status, { ORDER: STATUS, RETURN: RETURN_STATUS, CASE: CASE_STATUS, SUBSCRIPTION: SUBSCRIPTION_STATUS, RECALL: RECALL_STATUS }[h.type]) : "";
    const more = [h.detail, h.why].filter(Boolean).map(escapeHtml).join(" · ");
    return `<li role="option" id="quick${i}" data-quick="${i}"><span class="kind">${QUICK_KIND[h.type]}</span>
      <span class="hit">${escapeHtml(h.title)}${more ? `<span class="sub">${more}</span>` : ""}</span>${status}</li>`;
  }).join("");
  $("quickNote").textContent = note;
  pickQuick(0);
}

function pickQuick(i) {
  state.quickAt = i;
  $("quickHits").querySelectorAll("li").forEach((li, n) => {
    li.setAttribute("aria-selected", String(n === i));
    if (n === i) li.scrollIntoView({ block: "nearest" });
  });
  if (state.quickHits.length) $("quickInput").setAttribute("aria-activedescendant", `quick${i}`);
  else $("quickInput").removeAttribute("aria-activedescendant");
}

function openHit(hit) {
  if (!hit) return;
  $("quickDialog").close();
  if (hit.type === "ORDER") { showView("orders"); select(hit.id); }
  else if (hit.type === "RETURN") selectReturn(hit.id);
  else if (hit.type === "CASE") selectCase(hit.id);
  else if (hit.type === "CUSTOMER") openCustomer(hit.id);
  else showView({ SUBSCRIPTION: "subscriptions", PROMO_CODE: "promotions", GIFT_CARD: "promotions" }[hit.type] || "inventory");
}

function quickKey(event) {
  const n = state.quickHits.length;
  if (event.key === "Enter") { event.preventDefault(); openHit(state.quickHits[state.quickAt]); }
  else if (n && (event.key === "ArrowDown" || event.key === "ArrowUp")) {
    event.preventDefault();
    pickQuick((state.quickAt + (event.key === "ArrowDown" ? 1 : n - 1)) % n);
  }
}

// --- One customer across orders, returns, cases, subscriptions and messages ---

const CUSTOMER_EVENT = { ORDER: "Order", RETURN: "Return", CASE: "Support case", SUBSCRIPTION: "Subscription", MESSAGE: "Message" };
const CUSTOMER_WHAT = { PLACED: "placed", REQUESTED: "requested", OPENED: "opened", STARTED: "started", CLOSED: "closed" };

function customerLink(email) {
  return `<button type="button" class="link customer-link" data-customer="${escapeHtml(email)}" title="Everything about this customer">${escapeHtml(email)}</button>`;
}

/** Opens the dialog on one customer, or (null) on the list to search in. */
function openCustomer(email) {
  clearTimeout(state.customerTimer);
  if (!$("customerDialog").open) $("customerDialog").showModal();
  if (email) loadCustomer(email);
  else {
    $("customerSearch").value = "";
    $("customerSearch").focus();
    searchCustomers();
  }
}

async function searchCustomers() {
  const ask = state.customerAsk = {}; // an older answer must not replace a newer one
  $("customerDialogTitle").textContent = "Customers";
  try {
    const q = $("customerSearch").value.trim();
    const [found, segments] = await Promise.all([api(`/customers?limit=25&q=${encodeURIComponent(q)}`),
      q ? null : api("/customers/segments?members=25").catch(() => null)]);
    if (state.customerAsk !== ask) return;
    state.segments = segments;
    $("customerBody").innerHTML = (segments ? segmentCards(segments) : "") + (found.length === 0 ? `<p class="muted">No customer has that in their address.</p>` : `
      <h3>${$("customerSearch").value.trim() ? "Found" : "Latest to order"}${found.length === 25 ? " (first 25)" : ""}</h3>
      <ul class="cust-list">${found.map((c) => `
        <li><span>${customerLink(c.email)}</span>
          <span class="muted small">${count.format(c.orders)} order${c.orders === 1 ? "" : "s"}${c.running ? `, ${count.format(c.running)} in progress` : ""} · ${eur.format(c.spent)} spent · ${escapeHtml(ago(c.lastOrderAt))}</span></li>`).join("")}</ul>`);
  } catch (e) {
    if (state.customerAsk === ask) $("customerBody").innerHTML = `<p class="muted">${escapeHtml(e.message)}</p>`;
  }
}

async function loadCustomer(email) {
  const ask = state.customerAsk = {};
  $("customerDialogTitle").textContent = "Customer";
  $("customerBody").innerHTML = `<p class="muted">Loading…</p>`;
  try {
    const c = await api(`/customers/one?email=${encodeURIComponent(email)}`);
    if (state.customerAsk === ask) renderCustomer(c);
  } catch (e) {
    if (state.customerAsk === ask) $("customerBody").innerHTML = `<p class="muted">${escapeHtml(e.message)}</p>`;
  }
}

function customerOpen(type, id) {
  return `<button type="button" class="link customer-link order-id" data-cust-open="${escapeHtml(type)}:${escapeHtml(id)}">${escapeHtml(id)}</button>`;
}

function renderCustomer(c) {
  const t = c.totals;
  const tile = (label, value, more) => `<div class="ct-tile"><span class="muted small">${label}</span><strong>${value}</strong>${more ? `<span class="muted small">${more}</span>` : ""}</div>`;
  const openBadge = { CASE: CASE_STATUS, RETURN: RETURN_STATUS, SUBSCRIPTION: SUBSCRIPTION_STATUS };
  const openWhat = (o) => (o.type === "CASE" ? TOPICS[o.what] || o.what : o.type === "RETURN" ? REASONS[o.what] || o.what : `every ${formatInterval(o.what)}`);
  $("customerBody").innerHTML = `
    <h3 class="email">${escapeHtml(c.email)} <span class="badge">${escapeHtml(c.tier)}</span></h3>
    <p class="muted small">${c.firstOrderAt ? `First order ${escapeHtml(ago(c.firstOrderAt))}, latest ${escapeHtml(ago(c.lastOrderAt))}` : "No orders yet"}</p>
    <div class="ct-tiles">
      ${tile("Orders", count.format(t.orders), `${count.format(t.completed)} completed, ${count.format(t.notCompleted)} not`)}
      ${tile("Spent", eur.format(t.spent), "completed orders")}
      ${tile("Refunded", eur.format(t.refunded), `${count.format(t.returns)} return${t.returns === 1 ? "" : "s"}`)}
      ${tile("Support cases", count.format(t.cases))}
      ${t.giftCards ? tile("Gift cards", eur.format(t.giftCardBalance), `left on ${count.format(t.giftCards)}`) : ""}
    </div>
    <h3>In progress</h3>
    ${c.running.length === 0 ? `<p class="muted small">No orders in progress.</p>` : `<ul class="cust-list">${c.running.map((o) => `
      <li><span>${customerOpen("ORDER", o.orderId)} ${badge(o.status)}${o.incident ? `<span class="badge bad">Incident</span>` : ""}<br>
        <span class="small">${o.steps.length ? `Now at: ${escapeHtml(o.steps.join(", "))}` : "Camunda doesn't show a step right now"}</span></span>
        <time>${eur.format(o.toPay)} · ${escapeHtml(ago(o.createdAt))}</time></li>`).join("")}</ul>
      ${c.moreRunning ? `<p class="muted small">and ${count.format(c.moreRunning)} older</p>` : ""}`}
    ${c.open.length === 0 ? "" : `<h3>Open returns, cases and subscriptions${c.open.length > 5 ? ` (${count.format(c.open.length)})` : ""}</h3>
      <ul class="cust-list cust-history" tabindex="0" aria-label="Open returns, cases and subscriptions">${c.open.map((o) => `
        <li><span>${customerOpen(o.type, o.id)} ${badge(o.status, openBadge[o.type])}<br>
          <span class="small">${CUSTOMER_EVENT[o.type]}: ${escapeHtml(openWhat(o))}</span></span>
          <time>${escapeHtml(ago(o.since))}</time></li>`).join("")}</ul>`}
    <h3>History</h3>
    <ul class="cust-list cust-history" tabindex="0" aria-label="History">${c.history.map((e) => `
      <li><span>${customerEvent(e)}</span><time title="${escapeHtml(e.at)}">${escapeHtml(dateTime.format(new Date(e.at)))}</time></li>`).join("")}</ul>`;
}

function customerEvent(e) {
  const link = customerOpen(e.subjectType, e.id);
  if (e.type === "MESSAGE") return `Message about ${link}<br><span class="small what">${escapeHtml(e.detail)}</span>`;
  const known = { ORDER: STATUS, RETURN: RETURN_STATUS, SUBSCRIPTION: SUBSCRIPTION_STATUS }[e.type] || {};
  const what = CUSTOMER_WHAT[e.what] || (known[e.what] ? known[e.what].label.toLowerCase() : e.what);
  const detail = !e.detail ? "" : e.what === "PLACED" || e.what === "REFUNDED" ? eur.format(e.detail)
    : e.type === "RETURN" ? REASONS[e.detail] || e.detail : e.type === "SUBSCRIPTION" ? `every ${formatInterval(e.detail)}`
    : TOPICS[e.detail] || e.detail;
  return `${CUSTOMER_EVENT[e.type]} ${link} ${escapeHtml(what)}${detail ? `<span class="what"> · ${escapeHtml(detail)}</span>` : ""}`;
}

/** The order, return, case or subscription behind a link in the dialog. */
/** The segment cards above the customer list: how many customers and how much of the spend each has. */
function segmentCards(r) {
  if (!r.customers) return "";
  return `<h3 class="tip" title="Customer segments (RFM): each customer gets a score from 1 to 5 for recency (how recently they bought), frequency (how often) and money (how much they spent), compared with the other customers. The scores decide the segment. Click a segment to see its customers.">Segments</h3>
    <p class="muted small">By completed orders of the last ${count.format(r.days)} days: ${count.format(r.customers)} customers${r.noPurchase ? `; ${count.format(r.noPurchase)} more ordered without buying` : ""}.</p>
    <div class="seg-grid">${r.segments.map((g) => `<button type="button" class="seg-card" data-segment="${g.segment}" ${g.customers ? "" : "disabled"} title="${escapeHtml(g.description)}">
      <span class="seg-name">${escapeHtml(g.label)}</span>
      <span class="seg-count">${count.format(g.customers)}</span>
      <span class="muted small">${count.format(g.share)}% · ${eur.format(g.spent)}</span></button>`).join("")}</div>`;
}

function showSegment(key) {
  const g = state.segments && state.segments.segments.find((s) => s.segment === key);
  if (!g) return;
  state.customerAsk = {};
  $("customerDialogTitle").textContent = `Customers: ${g.label}`;
  $("customerBody").innerHTML = `<p><button type="button" class="link" data-segment-back>← All customers</button></p>
    <p class="muted small">${escapeHtml(g.description)}. ${count.format(g.customers)} customer${g.customers === 1 ? "" : "s"}, ${eur.format(g.spent)} spent${g.customers > g.members.length ? `; the ${count.format(g.members.length)} who spent the most:` : ":"}</p>
    <ul class="cust-list">${g.members.map((m) => `
      <li><span>${customerLink(m.email)}</span>
        <span class="muted small">${count.format(m.orders)} order${m.orders === 1 ? "" : "s"} · ${eur.format(m.spent)} · last ${m.daysSince === 0 ? "today" : `${count.format(m.daysSince)} day${m.daysSince === 1 ? "" : "s"} ago`}
          <span class="badge info" title="Recency, frequency, spend: 1 (lowest fifth of the customers) to 5 (highest)">R${m.r} F${m.f} M${m.m}</span></span></li>`).join("")}</ul>`;
}

function openFromCustomer(event) {
  const seg = event.target.closest("[data-segment]");
  if (seg) { showSegment(seg.dataset.segment); return; }
  if (event.target.closest("[data-segment-back]")) { searchCustomers(); return; }
  const button = event.target.closest("[data-cust-open]");
  if (!button) return;
  const at = button.dataset.custOpen.indexOf(":");
  const type = button.dataset.custOpen.slice(0, at), id = button.dataset.custOpen.slice(at + 1);
  $("customerDialog").close();
  if (type === "ORDER") { showView("orders"); select(id); }
  else if (type === "RETURN") selectReturn(id);
  else if (type === "CASE") selectCase(id);
  else showView("subscriptions");
}

// ---------- Possible duplicate orders ----------

function openDuplicates() {
  $("dupDialog").showModal();
  loadDuplicates();
}

function loadDuplicates() {
  const key = `${$("dupDays").value}/${$("dupWithin").value}`;
  api(`/orders/duplicates?days=${$("dupDays").value}&withinMinutes=${$("dupWithin").value}`)
    .then((r) => { if (`${$("dupDays").value}/${$("dupWithin").value}` === key) renderDuplicates(r); })
    .catch((e) => { $("dupBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderDuplicates(r) {
  const n = (v) => count.format(v);
  if (!r.groups.length) {
    $("dupBody").innerHTML = `<p class="small">None among the ${n(r.ordersChecked)} orders of this time.</p>`;
    return;
  }
  $("dupBody").innerHTML = `<p class="small">${n(r.groups.length)} group${r.groups.length === 1 ? "" : "s"} among ${n(r.ordersChecked)} orders${r.running ? `; <strong>${n(r.running)}</strong> later order${r.running === 1 ? " is" : "s are"} still running and can be cancelled` : ""}.</p>
    ${r.groups.map((g) => `<div class="dup-group">
      <p class="small"><strong>${escapeHtml(g.customerEmail)}</strong> · ${eur.format(g.amount)} · ${n(g.orders.length)} orders ${g.spanSeconds < 1 ? "within a second" : `in ${duration(g.spanSeconds * 1000)}`}
        ${g.sameItems ? '<span class="badge warn">same items</span>' : '<span class="badge">other items</span>'}</p>
      <table class="small"><tbody>${g.orders.map((o, i) => `<tr>
        <td><button type="button" class="link order-id" data-dup-order="${escapeHtml(o.orderId)}">${escapeHtml(o.orderId)}</button></td>
        <td>${badge(o.status)}</td><td>${escapeHtml(o.source || "")}</td><td>${escapeHtml(dateTime.format(new Date(o.createdAt)))}</td>
        <td>${i > 0 && o.running ? `<button type="button" class="link" data-dup-cancel="${escapeHtml(o.orderId)}" title="Cancels this later order: publishes the CancelOrder message to its process (it refunds if the order was charged)">Cancel</button>` : i === 0 ? '<span class="muted">first</span>' : ""}</td></tr>`).join("")}</tbody></table>
    </div>`).join("")}`;
}

function duplicatesClick(e) {
  const open = e.target.closest("[data-dup-order]");
  if (open) { $("dupDialog").close(); showView("orders"); select(open.dataset.dupOrder); return; }
  const cancel = e.target.closest("[data-dup-cancel]");
  if (!cancel) return;
  const id = cancel.dataset.dupCancel;
  if (!confirm(`Cancel order ${id}? If the card was already charged, it is refunded.`)) return;
  cancel.disabled = true;
  api(`/orders/${encodeURIComponent(id)}/cancel`, { method: "POST" })
    .then(() => { toast(`Cancel sent for ${id}`); setTimeout(loadDuplicates, 2500); })
    .catch((err) => { cancel.disabled = false; toast(err.message, true); });
}

// ---------- Sales report ----------

function openSales() {
  $("salesDialog").showModal();
  loadSales();
}

function loadSales() {
  const zone = Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
  const days = $("salesDays").value;
  api(`/reports/sales?days=${days}&zone=${encodeURIComponent(zone)}`)
    .then((r) => { if ($("salesDays").value === days) { state.sales = r; renderSales(); } })
    .catch((e) => { $("salesBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

/** "2026-12-10" is a day, not a moment: shown as it is, whatever the time zone. */
const salesDay = new Intl.DateTimeFormat("en", { month: "short", day: "numeric", timeZone: "UTC" });
const salesWeekday = new Intl.DateTimeFormat("en", { weekday: "short", month: "short", day: "numeric", timeZone: "UTC" });

/** "+12%" against the period before; nothing when there was none to compare with. */
function salesChange(now, before) {
  if (!before) return `<span class="muted small">none in the ${state.sales.days.length} days before</span>`;
  const p = Math.round((now - before) / before * 100);
  return `<span class="muted small">${p > 0 ? "+" : p < 0 ? "−" : "±"}${count.format(Math.abs(p))}% on the ${state.sales.days.length} days before</span>`;
}

function renderSales() {
  const { now, before, days, tiers, countries, sources, customers } = state.sales;
  const ended = now.completed + now.failed;
  const table = (title, groups) => `<div><h3>${title}</h3><table class="small"><thead><tr><th></th><th class="num">Orders</th><th class="num">Revenue</th></tr></thead><tbody>
    ${groups.map((g) => `<tr><td>${g.name.includes("@") ? customerLink(g.name) : escapeHtml(g.name)}</td><td class="num">${count.format(g.orders)}</td><td class="num">${eur.format(g.revenue)}</td></tr>`).join("") || `<tr><td colspan="3" class="muted">None</td></tr>`}</tbody></table></div>`;
  const open = $("salesBody").querySelector("details")?.open;
  $("salesBody").innerHTML = `
    <p class="small muted">An order counts on the day it was placed; its money counts once it is completed. The latest days still grow.</p>
    <div class="ct-tiles">
      <div class="ct-tile"><span class="muted small">Revenue</span><strong>${eur.format(now.revenue)}</strong>${salesChange(now.revenue, before.revenue)}</div>
      <div class="ct-tile"><span class="muted small">Orders</span><strong>${count.format(now.orders)}</strong>${salesChange(now.orders, before.orders)}</div>
      <div class="ct-tile"><span class="muted small">Average order</span><strong>${now.average == null ? "–" : eur.format(now.average)}</strong><span class="muted small">${eur.format(now.discounts)} discounts given</span></div>
      <div class="ct-tile"><span class="muted small">Went through</span><strong>${ended ? `${Math.round(now.completed / ended * 100)}%` : "–"}</strong><span class="muted small">of ${count.format(ended)} that ended; ${count.format(now.running)} still run</span></div>
      <div class="ct-tile"><span class="muted small">Refunded since</span><strong>${eur.format(now.refunded)}</strong><span class="muted small">not taken off the revenue</span></div>
    </div>
    <div class="tp-charts" id="salesChart">
      <div class="tp-title small"><strong>Revenue per day, in EUR</strong></div>
      <div id="salesSvg"></div>
      <div class="tp-tip small" id="salesTip" role="status" hidden></div>
    </div>
    <details class="tp-table"${open ? " open" : ""}><summary class="small">Show the days as a table</summary>
      <div class="table-wrap"><table class="small"><thead><tr><th>Day</th><th class="num">Orders</th><th class="num">Completed</th><th class="num">Revenue</th></tr></thead><tbody>
        ${[...days].reverse().map((d, i) => `<tr><td>${salesWeekday.format(new Date(d.day))}${i ? "" : ' <span class="muted">so far</span>'}</td><td class="num">${count.format(d.orders)}</td><td class="num">${count.format(d.completed)}</td><td class="num">${eur.format(d.revenue)}</td></tr>`).join("")}</tbody></table></div></details>
    <div class="sales-groups">${table("Customer tier", tiers)}${table("Country", countries)}${table("Where orders came from", sources)}${table("Best customers", customers)}</div>`;
  drawSales();
}

function drawSales() {
  const days = state.sales.days;
  const n = days.length;
  const left = 58, width = Math.max(280, Math.floor($("salesSvg").clientWidth)), height = TP.top + TP.flow + TP.axis;
  const band = (width - left - TP.right) / n;
  const ticks = countTicks(Math.max(...days.map((d) => d.revenue)));
  const y = (v) => TP.top + TP.flow * (1 - v / ticks[ticks.length - 1]);
  const mid = (i) => left + band * (i + 0.5);
  const thick = Math.max(2, Math.min(24, band * 0.7));
  const every = Math.max(1, Math.ceil(50 / band));
  const column = (i) => {
    const y1 = Math.min(y(days[i].revenue), y(0) - 1), x = mid(i) - thick / 2, c = Math.min(4, thick / 2, y(0) - y1);
    return days[i].revenue > 0
      ? `<path class="tp-started" d="M${x},${y(0)}V${y1 + c}Q${x},${y1} ${x + c},${y1}H${x + thick - c}Q${x + thick},${y1} ${x + thick},${y1 + c}V${y(0)}Z"></path>` : "";
  };
  $("salesSvg").innerHTML = `<svg class="tp-svg" width="${width}" height="${height}" viewBox="0 0 ${width} ${height}" role="img" aria-label="Revenue per day; the table below has every number">
    ${ticks.map((v) => `<line class="${v ? "tp-grid" : "tp-base"}" x1="${left}" x2="${width - TP.right}" y1="${y(v)}" y2="${y(v)}"></line><text x="${left - 8}" y="${y(v) + 4}" text-anchor="end">${count.format(v)}</text>`).join("")}
    ${days.map((d, i) => `<g class="tp-bucket" data-day="${i}">${column(i)}</g>${(n - 1 - i) % every ? "" : `<text x="${mid(i)}" y="${height - 5}" text-anchor="middle">${salesDay.format(new Date(d.day))}</text>`}`).join("")}</svg>`;
  const tip = $("salesTip");
  const show = (i) => {
    document.querySelectorAll("#salesSvg [data-day]").forEach((g) => g.classList.toggle("tp-off", i != null && Number(g.dataset.day) !== i));
    tip.hidden = i == null;
    if (i == null) return;
    tip.innerHTML = `<div class="muted">${salesWeekday.format(new Date(days[i].day))}${i === n - 1 ? " so far" : ""}</div><div><strong>${eur.format(days[i].revenue)}</strong></div><div>${count.format(days[i].orders)} order${days[i].orders === 1 ? "" : "s"}, ${count.format(days[i].completed)} completed</div>`;
    const gap = thick / 2 + 10;
    tip.style.left = `${Math.max(0, mid(i) + gap + tip.offsetWidth > width ? mid(i) - gap - tip.offsetWidth : mid(i) + gap)}px`;
  };
  $("salesChart").onpointermove = (e) => {
    const i = Math.floor((e.clientX - $("salesSvg").getBoundingClientRect().left - left) / band);
    show(i >= 0 && i < n ? i : null);
  };
  $("salesChart").onpointerleave = () => show(null);
}

const IMPORT_STATE = {
  READY: ["ready", "ok"], PLACED: ["placed", "ok"], ALREADY_IMPORTED: ["already imported", "info"],
  INVALID: ["wrong", "bad"], FAILED: ["not placed", "bad"],
};

function openImport() {
  $("importForm").reset();
  $("importReport").innerHTML = "";
  $("submitImport").disabled = true;
  $("submitImport").textContent = "Place orders";
  $("importDialog").showModal();
}

/** Checks the file as soon as it is picked: what would be placed, and what is wrong. */
async function checkImport() {
  const file = $("importFile").files[0];
  $("submitImport").disabled = true;
  if (!file) { $("importReport").innerHTML = ""; return; }
  $("importReport").innerHTML = `<p class="small muted">Checking…</p>`;
  try {
    renderImport(await api("/orders/import/check", { method: "POST", csv: file }));
  } catch (e) {
    $("importReport").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`;
  }
}

async function runImport(event) {
  event.preventDefault();
  const file = $("importFile").files[0];
  if (!file) return;
  $("submitImport").disabled = true;
  try {
    const report = await api("/orders/import", { method: "POST", csv: file });
    renderImport(report);
    toast(`${report.placed} order${report.placed === 1 ? "" : "s"} placed`);
  } catch (e) {
    if (e.data && e.data.results) renderImport(e.data);
    else $("importReport").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`;
  }
  refresh();
}

function renderImport(r) {
  const parts = [[r.ready, "ready"], [r.placed, "placed"], [r.alreadyImported, "already imported"], [r.invalid, "wrong"], [r.failed, "not placed"]]
    .filter(([n]) => n > 0).map(([n, what]) => `${n} ${what}`);
  $("importReport").innerHTML = `
    <p class="small"><strong>${r.rows} order${r.rows === 1 ? "" : "s"}: ${parts.join(", ")}.</strong>${r.invalid ? " Nothing is placed until every line is right." : ""}</p>
    <div class="table-wrap import-rows"><table>
      <thead><tr><th class="num">Line</th><th>Order</th><th class="num">Amount</th><th>Result</th></tr></thead>
      <tbody>${r.results.map((x) => `<tr>
        <td class="num">${x.line}</td>
        <td>${escapeHtml(x.customerEmail || "–")}<span class="sub">${escapeHtml(x.items.map((i) => `${i.quantity} × ${i.sku}`).join(", "))}</span></td>
        <td class="num">${x.amount == null ? "–" : eur.format(x.amount)}</td>
        <td><span class="badge ${IMPORT_STATE[x.state][1]}">${IMPORT_STATE[x.state][0]}</span>${["PLACED", "ALREADY_IMPORTED"].includes(x.state)
          ? ` <button type="button" class="link" data-import-order="${escapeHtml(x.orderId)}">${escapeHtml(x.orderId)}</button>` : ""}
          ${x.problems.map((p) => `<span class="sub bad-text">${escapeHtml(p)}</span>`).join("")}${x.warnings.map((w) => `<span class="sub warn-text">${escapeHtml(w)}</span>`).join("")}</td>
      </tr>`).join("")}</tbody></table></div>`;
  const left = r.invalid ? 0 : r.ready + r.failed;
  $("submitImport").disabled = left === 0;
  $("submitImport").textContent = left ? `Place ${left} order${left === 1 ? "" : "s"}` : "Place orders";
}

/** The dialog starts with the filter and search of the list. */
function openExport() {
  const form = $("exportForm");
  form.elements.status.value = state.filter;
  form.elements.q.value = state.search.trim();
  $("exportDialog").showModal();
  countExport();
}

function exportParams() {
  const form = $("exportForm").elements;
  const params = new URLSearchParams({ status: form.status.value, zone: Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC" });
  ["q", "from", "to"].forEach((name) => { if (form[name].value.trim()) params.set(name, form[name].value.trim()); });
  return params;
}

let exportCounts = 0;
function countExport() {
  const mine = ++exportCounts; // answers can overtake each other while typing
  return api(`/orders/export/count?${exportParams()}`)
    .then((r) => ({ text: r.orders ? `${count.format(r.orders)} order${r.orders === 1 ? "" : "s"}` : "No order matches.", ok: r.orders > 0 }))
    .catch((e) => ({ text: e.message, ok: false, bad: true }))
    .then((r) => {
      if (mine !== exportCounts) return;
      $("exportCount").textContent = r.text;
      $("exportCount").classList.toggle("bad-text", Boolean(r.bad));
      $("submitExport").disabled = !r.ok;
    });
}

function downloadExport(event) {
  event.preventDefault();
  const link = document.createElement("a");
  link.href = new URL(`/orders/export.csv?${exportParams()}`, location.origin).href;
  link.download = "";
  document.body.append(link);
  link.click();
  link.remove();
  $("exportDialog").close();
}

function restockProduct(button, sku) {
  runAction(button, "Starting…",
    () => api(`/inventory/${encodeURIComponent(sku)}/restock`, { method: "POST" }),
    `Restock started for ${sku}: the supplier delivers in a few seconds`);
}

function renderTable() {
  const term = state.search.trim().toLowerCase();
  const rows = (state.tag ? state.tagged : state.orders).filter((o) =>
    (state.filter === "all" || (state.filter === "backorder" ? waitingForStock(o) : groupOf(o.status) === state.filter)) &&
    (!term || [o.orderId, o.customerEmail, o.source, o.status].some((v) => String(v || "").toLowerCase().includes(term))));

  $("emptyState").hidden = state.orders.length > 0;
  const more = state.stats && state.stats.total > state.orders.length;
  $("listNote").hidden = !more && !state.tag;
  if (state.tag) {
    $("listNote").textContent = `Orders with the tag ${state.tag}, from all ${state.stats ? state.stats.total : ""} orders${state.tagged.length >= ORDER_LIMIT ? ` (the latest ${ORDER_LIMIT})` : ""}; filters and search apply to these.`;
  } else if (more) {
    $("listNote").textContent = `Showing the latest ${state.orders.length} of ${state.stats.total} orders; filters and search apply to these.`;
  }
  $("orderRows").innerHTML = rows.map((o) => `
    <tr data-id="${escapeHtml(o.orderId)}" tabindex="0" class="${o.orderId === state.selectedId ? "selected" : ""}">
      <td><span class="order-id">${escapeHtml(o.orderId)}</span>${(state.noteCounts || {})[o.orderId] ? `<span class="note-mark" title="Team notes">✎ ${state.noteCounts[o.orderId]}</span>` : ""}${((state.tags || {})[o.orderId] || []).map((t) => `<span class="tag">${escapeHtml(t)}</span>`).join("")}</td>
      <td>${escapeHtml(o.customerEmail)}<span class="sub">${escapeHtml(o.customerTier)}</span></td>
      <td class="num" title="${o.discount > 0 ? escapeHtml(`Ordered ${eur.format(o.amount)}, discount ${eur.format(o.discount)}`) : ""}">${eur.format(toPay(o))}${o.discount > 0
        ? `<span class="sub saving">−${eur.format(o.discount)}</span>`
        : o.amountUsd != null ? `<span class="sub">${usd.format(o.amountUsd)}</span>` : ""}</td>
      <td>${badge(o.status)}${o.recalledSku ? `<span class="sub">Recall of ${escapeHtml(o.recalledSku)}</span>`
        : waitingForStock(o) ? `<span class="sub warn-text">Waiting for restock</span>`
        : o.lastNotification === "ORDER_BLOCKED" ? `<span class="sub warn-text">Blocked by fraud checks</span>` : ""}</td>
      <td>${escapeHtml(o.source)}</td>
      <td title="${escapeHtml(o.createdAt)}">${escapeHtml(ago(o.createdAt))}</td>
    </tr>`).join("");
}

function select(orderId) {
  state.selectedId = orderId;
  state.detail = null;
  state.repair = null;
  $("dRepair").hidden = true;
  $("dShipWhy").hidden = true;
  $("dCompare").open = false;
  $("compareWith").value = "";
  $("dCompareBody").innerHTML = "";
  $("dTimeline").open = false;
  $("dTimelineBody").innerHTML = "";
  $("dMessages").open = false;
  $("dMessagesBody").innerHTML = "";
  $("dVariables").open = false;
  $("dVariablesBody").innerHTML = "";
  $("dPath").open = false;
  $("dPathBody").innerHTML = "";
  $("dNotes").open = false;
  $("noteList").innerHTML = "";
  $("noteText").value = "";
  $("noteAuthor").value = localStorage.getItem("approverName") || "";
  showNoteCount(0);
  loadNotes();
  $("tagText").value = "";
  renderTags([]);
  loadOrderTags();
  $("dNotifications").open = false;
  $("dNotificationsBody").innerHTML = "";
  $("dTimers").open = false;
  $("dTimersBody").innerHTML = "";
  $("dMove").open = false;
  $("dMoveBody").innerHTML = "";
  $("dComment").value = "";
  $("dApprover").value = localStorage.getItem("approverName") || "";
  renderTable();
  $("detailPlaceholder").hidden = true;
  $("detailBody").hidden = false;
  $("dOrderId").textContent = orderId;
  $("dMeta").textContent = "Loading…";
  api(`/orders/${encodeURIComponent(orderId)}`)
    .then((d) => { if (state.selectedId === orderId) { state.detail = d; renderDetail(); } })
    .catch((e) => toast(e.message, true));
  loadRepair(orderId);
}

// ---------- Order detail ----------

/** The fraud checks that ran (the inclusive gateway picks them per order), with their verdict. */
function fraudChecksText(order) {
  const checks = order.fraudChecks || [];
  if (!checks.length) return null;
  return checks.map((c) => `${FRAUD_CHECK_LABEL[c.check] || c.check}: ${c.reason}${c.blocked ? " (blocked)" : c.flagged ? " (red flag)" : ""}`)
    .join("; ") + (order.lastNotification === "ORDER_BLOCKED" ? ". Order blocked." : "");
}

/** Four-eyes rule: how many people must approve and who already decided. */
function deciders(order) {
  return Object.entries(order.approvalDecidedBy || {}).sort(([a], [b]) => a - b).map(([, name]) => name);
}

function fourEyesText(order) {
  if ((order.approvalsNeeded || 0) < 2) return "";
  const done = deciders(order);
  return done.length
    ? `Four-eyes rule: ${done.join(", ")} approved. A second person must decide now (not ${done.join(" or ")}).`
    : "Four-eyes rule: two different people must approve this order. Give your name to decide.";
}

/** Approval deadlines: who may decide, by when, and what the timers did so far. */
function remindersText(order) {
  const n = order.approvalReminders || 0;
  return n ? `${n} reminder${n === 1 ? "" : "s"} sent` : "";
}

function approvalDeadline(order) {
  if (!order.approvalDueAt) return "";
  const due = dateTime.format(new Date(order.approvalDueAt));
  const parts = order.approvalEscalatedAt
    ? [`Overdue since ${due}: handed over to the group "${order.approvalGroup}"`]
    : [`Offered to the group "${order.approvalGroup}", due ${due}; handed over to the managers if nobody decides by then`];
  if (remindersText(order)) parts.push(remindersText(order));
  return parts.join(" · ");
}

function approvalHistory(order) {
  const due = dateTime.format(new Date(order.approvalDueAt));
  const text = order.approvalEscalatedAt
    ? `Not decided by ${due}: handed over to the group "${order.approvalGroup}"`
    : `Due ${due}`;
  return remindersText(order) ? `${text} (${remindersText(order)})` : text;
}

function renderDetail() {
  const { order, process } = state.detail;
  const steps = process.activeSteps || [];
  const has = (id) => steps.some((s) => s.elementId === id);
  const waitingApproval = has(APPROVAL_STEP);

  $("dOrderId").textContent = order.orderId;
  $("dStatus").outerHTML = badge(order.status).replace("<span ", '<span id="dStatus" ');
  $("dMeta").textContent = `Created ${ago(order.createdAt)} · via ${order.source}` +
    (order.processInstanceKey ? ` · instance ${order.processInstanceKey}` : "");

  // Approval (user task) with the AI review
  $("dApproval").hidden = !waitingApproval;
  renderAi(process.aiReview, waitingApproval);
  const deadline = waitingApproval ? approvalDeadline(order) : "";
  $("dApprovalDue").hidden = !deadline;
  $("dApprovalDue").textContent = deadline;
  $("dApprovalDue").classList.toggle("overdue", Boolean(order.approvalEscalatedAt));
  const redFlags = (order.fraudChecks || []).filter((c) => c.flagged).map((c) => c.reason);
  $("dFraudNote").hidden = !waitingApproval || redFlags.length === 0;
  $("dFraudNote").textContent = `Fraud checks raised a red flag: ${redFlags.join("; ")}`;
  const fourEyes = waitingApproval ? fourEyesText(order) : "";
  $("dFourEyes").hidden = !fourEyes;
  $("dFourEyes").textContent = fourEyes;

  // Incidents
  const incidents = process.incidents || [];
  $("dIncidents").hidden = incidents.length === 0;
  $("dIncidents").innerHTML = incidents.map((i) => `
    <strong>Incident in ${escapeHtml(i.process)} at ${escapeHtml(i.elementId)}</strong>
    <p>${escapeHtml(i.errorMessage || i.errorType)}</p>`).join("") +
    (incidents.length ? `<p>Fix the cause, then retry it in Operate, or use the Repair box below.</p>` : "");

  // Where it is now
  let stepsHtml;
  if (!process.available) {
    stepsHtml = `<li class="done"><span class="pulse"></span>${escapeHtml(process.note || "Status not available yet")}</li>`;
  } else if (steps.length) {
    stepsHtml = steps.map((s) => `
      <li><span class="pulse"></span>${escapeHtml(s.elementName || s.elementId)}
      <span class="proc">${escapeHtml(s.process)}</span></li>`).join("");
  } else {
    const text = process.state === "COMPLETED" ? "Process finished" : process.state === "TERMINATED" ? "Process stopped" : "Between steps…";
    stepsHtml = `<li class="done"><span class="pulse"></span>${escapeHtml(text)}</li>`;
  }
  $("dSteps").innerHTML = stepsHtml;

  // Stock reservations per order line
  const lines = state.detail.reservations || [];
  $("dStock").innerHTML = lines.length
    ? lines.map((r) => `
      <li><span class="order-id">${escapeHtml(r.sku)}</span><span class="qty">× ${escapeHtml(r.quantity)}</span>
      ${r.reason ? `<span class="why">${escapeHtml(r.reason)}</span>` : ""}${badge(r.status, RESERVATION_STATUS)}</li>`).join("")
    : `<li class="muted">No stock reserved yet</li>`;

  // Facts
  const facts = [
    ["Customer", order.customerEmail],
    ["Tier", order.customerTier],
    ["Ordered", order.total != null && order.discount > 0 ? eur.format(order.amount) : null],
    ["Discounts", order.discount > 0 ? `−${eur.format(order.discount)}: ${(order.promotions || []).join(", ")}` : null],
    ["Promo code", order.promoCode ? `${order.promoCode} (${order.promoCodeStatus === "APPLIED" ? "applied" : order.promoCodeStatus})` : null],
    [amountLabel(order), eur.format(toPay(order)) + (order.amountUsd != null ? ` (${usd.format(order.amountUsd)})` : "")],
    ["Gift card", order.giftCardAmount > 0
      ? `${order.giftCardCode}: ${eur.format(order.giftCardAmount)}${FAILED.has(order.status) ? " (given back)" : ""}` : null],
    ["By card", order.giftCardAmount > 0 && order.transactionId ? eur.format(toPay(order) - order.giftCardAmount) : null],
    ["Payment", order.transactionId],
    ["Refund", order.refundId],
    ["Back-order", waitingForStock(order)
      ? `Waiting for ${order.backorderSkus.join(", ")} until ${dateTime.format(new Date(order.backorderUntil))}; cancelled if not restocked by then`
      : order.backorderUntil ? (order.status === "CANCELLED_NO_STOCK" ? "Waited for a restock that did not come in time" : "Waited for a restock") : null],
    ["Fraud checks", fraudChecksText(order)],
    ["Decided by", deciders(order).filter((n) => n !== "unknown").join(", ") || null],
    ["Approval deadline", order.approvalDueAt && !waitingApproval ? approvalHistory(order) : null],
    ["Recalled product", order.recalledSku ? `${order.recalledSku}: order stopped by the recall` : null],
    ["Shipping", shippingText(order)],
    ["Tracking", order.trackingNumber],
    ["Last message", order.lastNotification],
    ["Updated", ago(order.updatedAt)],
  ].filter(([, v]) => v);
  $("dFacts").innerHTML = facts.map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${k === "Customer" ? customerLink(v) : escapeHtml(v)}</dd>`).join("");

  renderOrderReturns(order);
  renderOrderSupport(order);
  loadForecast(order);
  renderAddress(order);
  loadShipWhy(order);

  // Actions
  const final = FINAL.has(order.status);
  $("btnDeliver").disabled = !has(DELIVERY_STEP);
  $("btnDeliver").title = has(DELIVERY_STEP) ? "Publishes the DeliveryConfirmed message" : "Only while the order waits for delivery";
  $("btnCancel").disabled = final;
  $("btnCancel").title = final ? "The order has already ended" : "Publishes the CancelOrder message (refunds if charged)";
  const operate = state.config && order.processInstanceKey;
  $("dOperate").hidden = !operate;
  const paid = order.transactionId || order.giftCardAmount > 0;
  $("dReceipt").hidden = !paid;
  if (paid) $("dReceipt").href = new URL(`/orders/${encodeURIComponent(order.orderId)}/receipt.html?zone=${encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC")}`, location.origin).href;
  if (operate) $("dOperate").href = `${state.config.operateUrl}/processes/${order.processInstanceKey}`;
}

/** The order's returns, and whether a new one can be requested (mirrors the server's rules). */
function renderOrderReturns(order) {
  const returns = state.detail.returns || [];
  const windowEnd = state.detail.returnWindowEndsAt ? new Date(state.detail.returnWindowEndsAt) : null;
  const delivered = order.status === "COMPLETED";
  $("dReturnsBox").hidden = !delivered && returns.length === 0;
  $("dReturns").innerHTML = returns.length
    ? returns.map((r) => `
      <li class="has-link"><button type="button" class="return-link" data-return="${escapeHtml(r.returnId)}">
        <span class="order-id">${escapeHtml(r.returnId)}</span>
        <span class="why">${escapeHtml(REASONS[r.reason] || r.reason)}</span>${badge(r.status, RETURN_STATUS)}
      </button></li>`).join("")
    : `<li class="muted">No returns</li>`;

  const windowOpen = windowEnd && windowEnd > new Date();
  const blocking = returns.find((r) => r.status !== "EXPIRED");
  $("dReturnWindow").textContent = !delivered ? ""
    : windowOpen ? `Return window open until ${dateTime.format(windowEnd)}.`
    : windowEnd ? `Return window closed on ${dateTime.format(windowEnd)}.` : "";

  const button = $("btnRequestReturn");
  button.hidden = !delivered;
  button.disabled = !windowOpen || !!blocking;
  button.title = blocking ? `Already has return ${blocking.returnId}`
    : !windowOpen ? "The return window has closed" : "Starts the return process";
}

function renderAi(review, waitingApproval) {
  const box = $("dAi");
  const done = $("dAiDone");
  box.hidden = !(review && waitingApproval);
  done.hidden = !(review && !waitingApproval);
  if (!review) return;

  const rec = review.recommendation || "UNAVAILABLE";
  const recBadge = `<span class="badge ${AI_TONE[rec] ?? ""}">${escapeHtml(rec)}</span>`;
  if (waitingApproval) {
    $("dAiRec").outerHTML = recBadge.replace("<span ", '<span id="dAiRec" ');
    const hasScore = typeof review.riskScore === "number";
    $("dAiScoreRow").hidden = !hasScore;
    if (hasScore) {
      $("dAiScore").value = review.riskScore;
      $("dAiScoreText").textContent = `Risk ${review.riskScore}/100`;
    }
    $("dAiReason").textContent = review.reason || "";
  } else {
    done.innerHTML = `<div class="ai-head"><span>AI risk review</span>${recBadge}</div>` +
      (typeof review.riskScore === "number" ? `<div class="ai-score">Risk ${escapeHtml(review.riskScore)}/100</div>` : "") +
      `<p>${escapeHtml(review.reason || "")}</p>`;
  }
}

async function runAction(button, label, request, success) {
  const original = button.textContent;
  button.disabled = true;
  button.textContent = label;
  try {
    await request();
    toast(success);
    setTimeout(refresh, 300);
    setTimeout(refresh, 1500);
  } catch (e) {
    toast(e.message, true);
  } finally {
    button.textContent = original;
    button.disabled = false;
  }
}

// ---------- Delivery address (non-interrupting message event subprocess) ----------

function renderAddress(order) {
  const shipped = !!order.trackingNumber;
  const changeable = !FINAL.has(order.status) && !shipped && !!order.processInstanceKey;
  $("dAddress").textContent = order.shippingAddress || "No address given";
  $("dAddress").classList.toggle("muted", !order.shippingAddress);
  const notes = [];
  if (shipped) notes.push(`Handed to the carrier${order.shippedTo ? " with this address" : ""}: it can't be changed any more.`);
  else if (changeable) notes.push("Can be changed until the parcel is handed to the carrier.");
  if (order.addressChanges > 0) notes.push(`Changed ${order.addressChanges}×.`);
  if (order.addressChangeNote && order.addressChangeNote.startsWith("Refused")) notes.push(`Last request: ${order.addressChangeNote}.`);
  $("dAddressNote").textContent = notes.join(" ");
  $("dAddressForm").hidden = !changeable;
}

function changeAddress(event) {
  event.preventDefault();
  const id = state.selectedId;
  const address = $("dNewAddress").value.trim();
  if (!address) { toast("Type the new address first", true); return; }
  runAction($("btnChangeAddress"), "Sending…",
    () => api(`/orders/${encodeURIComponent(id)}/address`, { method: "POST", body: { address } }),
    `${id}: address change sent; the order applies it unless the parcel has left`)
    .then(() => { $("dNewAddress").value = ""; });
}

function decide(approved) {
  const id = state.selectedId;
  const button = approved ? $("btnApprove") : $("btnReject");
  const approver = $("dApprover").value.trim();
  if (approver) localStorage.setItem("approverName", approver);
  const order = state.detail && state.detail.order;
  const firstOfTwo = order && order.approvalsNeeded > 1 && deciders(order).length === 0;
  runAction(button, approved ? "Approving…" : "Rejecting…",
    () => api(`/orders/${encodeURIComponent(id)}/approval`, { method: "POST",
      body: { approved, comment: $("dComment").value.trim(), approver: approver || null } }),
    !approved ? `${id} rejected: the customer is told`
      : firstOfTwo ? `${id}: first approval recorded; a second person must approve`
      : `${id} approved: payment and shipping start now`)
    .then(() => { $("dComment").value = ""; });
}

// ---------- Returns ----------

function renderReturns() {
  $("returnsEmpty").hidden = state.returns.length > 0;
  $("returnRows").innerHTML = state.returns.map((r) => `
    <tr data-return="${escapeHtml(r.returnId)}" tabindex="0" class="${r.returnId === state.returnId ? "selected" : ""}">
      <td><span class="order-id">${escapeHtml(r.returnId)}</span></td>
      <td><span class="order-id">${escapeHtml(r.orderId)}</span></td>
      <td>${escapeHtml(REASONS[r.reason] || r.reason)}</td>
      <td class="num">${r.refundAmount != null ? eur.format(r.refundAmount) : "–"}</td>
      <td>${badge(r.status, RETURN_STATUS)}</td>
      <td title="${escapeHtml(r.createdAt)}">${escapeHtml(ago(r.createdAt))}</td>
    </tr>`).join("");
}

const FOLLOW_UP = { THANK: "thanked", APOLOGY: "apology code", CASE: "support case" };

function loadFeedback() {
  const days = $("fbDays").value;
  api(`/feedback?days=${days}&limit=15`).then((s) => { if ($("fbDays").value === days) renderFeedback(s); })
    .catch((e) => { $("fbBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function stars(n) {
  return `<span class="stars" title="${n} of 5">${"★".repeat(n)}<span class="muted">${"★".repeat(5 - n)}</span></span>`;
}

function renderFeedback(s) {
  const n = (v) => count.format(v);
  if (!s.asked) { $("fbBody").innerHTML = `<p class="muted small">No order was asked in this time. Customers are asked a moment after an order is delivered.</p>`; return; }
  const most = Math.max(1, ...s.ratings);
  $("fbBody").innerHTML = `
    <p class="small">${n(s.asked)} asked: ${n(s.answered)} answered${s.answerRate == null ? "" : ` (${n(s.answerRate)}% of those that ended)`}, ${n(s.waiting)} waiting, ${n(s.noAnswer)} no answer${s.average == null ? "" : `. Average <strong>${s.average.toFixed(1)}</strong> of 5`}.
      Follow-ups: ${Object.entries(s.followUps).map(([k, v]) => `${n(v)} ${FOLLOW_UP[k]}`).join(", ")}.</p>
    ${s.answered ? `<div class="fb-bars">${s.ratings.map((c, i) => `<div class="fb-row"><span>${i + 1} ★</span><span class="fb-track"><span class="fb-bar" data-width="${Math.round((100 * c) / most)}"></span></span><span class="num">${n(c)}</span></div>`).join("")}</div>` : ""}
    <div class="table-wrap"><table class="small">
      <thead><tr><th>Order</th><th>Customer</th><th>Answer</th><th>Follow-up</th></tr></thead>
      <tbody>${s.latest.map((f) => `<tr>
        <td><button type="button" class="link order-id" data-fb-order="${escapeHtml(f.orderId)}">${escapeHtml(f.orderId)}</button><span class="sub">asked ${escapeHtml(ago(f.askedAt))}</span></td>
        <td>${escapeHtml(f.customerEmail)}${f.customerTier === "VIP" ? ' <span class="badge info">VIP</span>' : ""}</td>
        <td>${f.status === "ANSWERED" ? `${stars(f.rating)}${f.comment ? `<span class="sub">${escapeHtml(f.comment)}</span>` : ""}`
          : f.status === "NO_ANSWER" ? '<span class="muted">no answer</span>'
          : `<form class="fb-form" data-fb-answer="${escapeHtml(f.orderId)}"><select aria-label="Stars"><option value="5">5 ★</option><option value="4">4 ★</option><option value="3">3 ★</option><option value="2">2 ★</option><option value="1">1 ★</option></select><input maxlength="1000" placeholder="Comment" aria-label="Comment"><button type="submit">Record</button></form>`}</td>
        <td>${f.followUp ? escapeHtml(FOLLOW_UP[f.followUp] || f.followUp) : f.status === "ANSWERED" ? '<span class="muted">deciding…</span>' : ""}${f.promoCode ? `<span class="sub"><code>${escapeHtml(f.promoCode)}</code></span>` : ""}${f.caseId ? `<span class="sub">${escapeHtml(f.caseId)}</span>` : ""}</td></tr>`).join("")}</tbody></table></div>`;
  $("fbBody").querySelectorAll(".fb-bar").forEach((b) => { b.style.width = `${b.dataset.width}%`; });
}

function answerFeedback(event) {
  const form = event.target.closest("[data-fb-answer]");
  if (!form) return;
  event.preventDefault();
  const button = form.querySelector("button");
  button.disabled = true;
  api(`/orders/${encodeURIComponent(form.dataset.fbAnswer)}/feedback`, { method: "POST",
    body: { rating: Number(form.querySelector("select").value), comment: form.querySelector("input").value.trim() || null } })
    .then(() => { toast("Answer recorded: Camunda decides the follow-up"); loadFeedback(); setTimeout(loadFeedback, 3000); })
    .catch((e) => { button.disabled = false; toast(e.message, true); });
}

function feedbackClick(e) {
  const order = e.target.closest("[data-fb-order]");
  if (order) { showView("orders"); select(order.dataset.fbOrder); }
}

const WAITLIST_STATUS = { WAITING: ["waiting", "warn"], NOTIFIED: ["told: back in stock", "ok"], EXPIRED: ["ended", ""], LEFT: ["left", ""] };

function loadWaitlist() {
  api("/waitlist?limit=15").then(renderWaitlist)
    .catch((e) => { $("wlBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderWaitlist(w) {
  const n = (v) => count.format(v);
  const wanted = w.products.length
    ? `<p class="small">${n(w.waiting)} customer${w.waiting === 1 ? "" : "s"} waiting: ${w.products.slice(0, 6).map((p) => `<strong>${escapeHtml(p.name || p.sku)}</strong> ${n(p.waiting)}`).join(", ")}${w.products.length > 6 ? ", …" : ""}</p>`
    : `<p class="muted small">Nobody is waiting for a product.</p>`;
  $("wlBody").innerHTML = wanted + (w.entries.length ? `<div class="table-wrap"><table class="small">
    <thead><tr><th>Customer</th><th>Product</th><th>Status</th><th>Joined</th><th>Waits until</th><th></th></tr></thead>
    <tbody>${w.entries.map((e) => {
      const [label, tone] = WAITLIST_STATUS[e.status] || [e.status, ""];
      return `<tr><td>${escapeHtml(e.customerEmail)}<span class="sub">${escapeHtml(e.waitlistId)}</span></td>
        <td>${escapeHtml(e.productName || e.sku)}<span class="sub">${escapeHtml(e.sku)}</span></td>
        <td><span class="badge ${tone}">${escapeHtml(label)}</span>${e.stockWhenBack != null ? `<span class="sub">${n(e.stockWhenBack)} in stock then</span>` : ""}</td>
        <td>${escapeHtml(ago(e.createdAt))}</td><td>${e.status === "WAITING" ? escapeHtml(dateTime.format(new Date(e.waitUntil))) : e.endedAt ? `ended ${escapeHtml(ago(e.endedAt))}` : ""}</td>
        <td>${e.status === "WAITING" && !e.backInStockAt ? `<button type="button" class="link" data-wl-leave="${escapeHtml(e.waitlistId)}">Leave</button>` : ""}</td></tr>`;
    }).join("")}</tbody></table></div>` : "");
}

function joinWaitlist(event) {
  event.preventDefault();
  const sku = $("wlSku").value.trim(), email = $("wlEmail").value.trim();
  if (!sku) { $("wlSku").focus(); return; }
  if (!email) { $("wlEmail").focus(); return; }
  api("/waitlist", { method: "POST", body: { sku, email, days: Number($("wlDays").value) } })
    .then((e) => { $("wlEmail").value = ""; toast(`${e.customerEmail} waits for ${e.productName || e.sku}`); loadWaitlist(); })
    .catch((e) => toast(e.data && e.data.errors ? Object.values(e.data.errors).join("; ") : e.message, true));
}

function waitlistClick(e) {
  const leave = e.target.closest("[data-wl-leave]");
  if (!leave) return;
  leave.disabled = true;
  api(`/waitlist/${encodeURIComponent(leave.dataset.wlLeave)}`, { method: "DELETE" })
    .then(() => { toast("Leaving the waitlist"); setTimeout(loadWaitlist, 1500); })
    .catch((err) => { leave.disabled = false; toast(err.message, true); });
}

function loadScorecard() {
  const days = $("scoreDays").value;
  api(`/suppliers/scorecard?days=${days}`).then((r) => { if ($("scoreDays").value === days) renderScorecard(r); })
    .catch((e) => { $("scoreBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderScorecard(c) {
  if (!c.requests) { $("scoreBody").innerHTML = `<p class="muted small">No closed request in this time.</p>`; return; }
  const n = (v) => count.format(v);
  $("scoreBody").innerHTML = `
    <p class="small">${n(c.requests)} request${c.requests === 1 ? "" : "s"}, ${n(c.ordered)} ended in an order${c.withoutQuote ? `, ${n(c.withoutQuote)} got no quote in time` : ""}. Spent ${eur.format(c.spent)}${c.paidForSpeed > 0 ? `; ${eur.format(c.paidForSpeed)} of it because speed mattered more than the lowest quote` : ""}.</p>
    <div class="table-wrap"><table>
      <thead><tr><th>Supplier</th><th class="num">Asked</th><th class="num">Answered in time</th><th class="num" title="Half of its answers came at least this fast, late ones included">Time to answer</th><th class="num" title="Average, against the lowest quote of the same request">Price above lowest</th><th class="num">Delivers in</th><th class="num">Got the order</th><th class="num">Spent</th></tr></thead>
      <tbody>${c.suppliers.map((s) => `<tr><td>${escapeHtml(s.name)}</td><td class="num">${n(s.asked)}</td>
        <td class="num">${s.onTime == null ? "–" : `${n(s.onTime)}%`}${s.late + s.noAnswer ? `<span class="sub">${[s.late && `${n(s.late)} late`, s.noAnswer && `${n(s.noAnswer)} none`].filter(Boolean).join(", ")}</span>` : ""}</td>
        <td class="num">${duration(s.medianAnswerMillis)}</td><td class="num">${s.abovePercent == null ? "–" : s.abovePercent === 0 ? "lowest" : `+${n(s.abovePercent)}%`}</td>
        <td class="num">${s.leadTimeSeconds == null ? "–" : duration(s.leadTimeSeconds * 1000)}</td><td class="num">${n(s.won)}</td><td class="num">${eur.format(s.spent)}</td></tr>`).join("")}</tbody></table></div>`;
}

function loadReturnsReport() {
  const days = $("retDays").value;
  api(`/reports/returns?days=${days}`).then((r) => { if ($("retDays").value === days) renderReturnsReport(r); })
    .catch((e) => { $("retBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderReturnsReport(r) {
  if (!r.delivered) { $("retBody").innerHTML = `<p class="muted small">No order was delivered in this time.</p>`; return; }
  const n = (v) => count.format(v);
  const most = Math.max(1, ...r.reasons.map((x) => x.returns));
  const conditions = Object.entries(r.conditions).map(([c, v]) => `${n(v)} ${(CONDITIONS[c] || c).toLowerCase()}`).join(", ");
  $("retBody").innerHTML = `
    <div class="ct-tiles">
      <div class="ct-tile"><span class="muted small">Returned and refunded</span><strong>${n(r.rate)}%</strong><span class="muted small">${n(r.refunded)} of ${n(r.delivered)} orders delivered</span></div>
      <div class="ct-tile"><span class="muted small">Paid back</span><strong>${eur.format(r.money)}</strong></div>
      <div class="ct-tile"><span class="muted small">From request to decision</span><strong>${r.medianSeconds == null ? "–" : duration(r.medianSeconds * 1000)}</strong><span class="muted small">half took no longer</span></div>
      <div class="ct-tile"><span class="muted small">Back on the shelf</span><strong>${n(r.restocked)}</strong><span class="muted small">${conditions ? `arrived ${conditions}` : "nothing inspected yet"}</span></div>
    </div>
    ${r.reasons.length ? `<div class="table-wrap"><table>
      <thead><tr><th>Reason</th><th>Returns</th><th class="num"></th><th class="num">Refunded</th><th class="num">Rejected</th><th class="num">Expired</th><th class="num">Open</th><th class="num">Paid back</th></tr></thead>
      <tbody>${r.reasons.map((x) => `<tr><td>${escapeHtml(REASONS[x.reason] || x.reason)}</td>
        <td class="bar-cell"><div class="bar" aria-hidden="true"><i class="sold" data-width="${x.returns / most * 100}"></i></div></td><td class="num">${n(x.returns)}</td>
        <td class="num">${n(x.refunded)}</td><td class="num">${n(x.rejected)}</td><td class="num">${n(x.expired)}</td><td class="num">${n(x.open)}</td><td class="num">${eur.format(x.money)}</td></tr>`).join("")}</tbody></table></div>` : `<p class="muted small">Nothing came back.</p>`}
    ${r.products.length ? `<div class="table-wrap"><table>
      <thead><tr><th>Product</th><th class="num">Units delivered</th><th class="num">Came back</th><th class="num">Share</th><th>Most often because</th></tr></thead>
      <tbody>${r.products.map((p) => `<tr><td>${escapeHtml(p.name)}<span class="sub">${escapeHtml(p.sku)}</span></td><td class="num">${n(p.delivered)}</td><td class="num">${n(p.returned)}</td><td class="num">${n(p.rate)}%</td><td>${escapeHtml(REASONS[p.topReason] || p.topReason)}</td></tr>`).join("")}</tbody></table></div>` : ""}`;
  $("retBody").querySelectorAll("[data-width]").forEach((i) => { i.style.width = `${i.dataset.width}%`; });
}

function selectReturn(returnId) {
  showView("returns");
  if (state.returnId !== returnId) {
    $("rNote").value = "";
    $("rCondition").value = "AS_NEW";
  }
  state.returnId = returnId;
  state.returnDetail = null;
  renderReturns();
  $("rPlaceholder").hidden = true;
  $("rBody").hidden = false;
  $("rReturnId").textContent = returnId;
  $("rMeta").textContent = "Loading…";
  api(`/returns/${encodeURIComponent(returnId)}`)
    .then((d) => { if (state.returnId === returnId) { state.returnDetail = d; renderReturnDetail(); } })
    .catch((e) => toast(e.message, true));
}

function renderReturnDetail() {
  const { return: ret, process } = state.returnDetail;
  const steps = process.activeSteps || [];
  const has = (id) => steps.some((s) => s.elementId === id);

  $("rReturnId").textContent = ret.returnId;
  $("rStatus").outerHTML = badge(ret.status, RETURN_STATUS).replace("<span ", '<span id="rStatus" ');
  $("rMeta").textContent = `For order ${ret.orderId} · requested ${ago(ret.createdAt)}` +
    (ret.processInstanceKey ? ` · instance ${ret.processInstanceKey}` : "");

  $("rAwaiting").hidden = ret.status !== "AWAITING_ITEM";
  $("rInspect").hidden = !(ret.status === "INSPECTING" && has(INSPECT_STEP));

  const incidents = process.incidents || [];
  $("rIncidents").hidden = incidents.length === 0;
  $("rIncidents").innerHTML = incidents.map((i) => `
    <strong>Incident in ${escapeHtml(i.process)} at ${escapeHtml(i.elementId)}</strong>
    <p>${escapeHtml(i.errorMessage || i.errorType)}</p>`).join("") +
    (incidents.length ? `<p>Fix the cause, then retry it in Operate.</p>` : "");

  let stepsHtml;
  if (!process.available) {
    stepsHtml = `<li class="done"><span class="pulse"></span>${escapeHtml(process.note || "Status not available yet")}</li>`;
  } else if (steps.length) {
    stepsHtml = steps.map((s) => `
      <li><span class="pulse"></span>${escapeHtml(s.elementName || s.elementId)}
      <span class="proc">${escapeHtml(s.process)}</span></li>`).join("");
  } else {
    const text = process.state === "COMPLETED" ? "Process finished" : process.state === "TERMINATED" ? "Process stopped" : "Between steps…";
    stepsHtml = `<li class="done"><span class="pulse"></span>${escapeHtml(text)}</li>`;
  }
  $("rSteps").innerHTML = stepsHtml;

  const facts = [
    ["Order", ret.orderId],
    ["Reason", REASONS[ret.reason] || ret.reason],
    ["Comment", ret.customerComment],
    ["Return label", ret.returnLabel],
    ["Condition", CONDITIONS[ret.condition] || ret.condition],
    ["Inspection note", ret.inspectionNote],
    ["Refund", ret.refundId ? `${eur.format(ret.refundAmount)} (${ret.refundId})` : null],
    ["To gift card", ret.giftCardRefund > 0 ? `${eur.format(ret.giftCardRefund)} of the refund went back on the gift card` : null],
    ["Back in stock", ret.status === "REFUNDED" || ret.restocked ? (ret.restocked ? "Yes" : "No (not resellable)") : null],
    ["Last message", ret.lastNotification],
    ["Updated", ago(ret.updatedAt)],
  ].filter(([, v]) => v);
  $("rFacts").innerHTML = facts.map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${escapeHtml(v)}</dd>`).join("");

  renderReturnPhotos(ret, state.returnDetail.photos || []);

  const operate = state.config && ret.processInstanceKey;
  $("rOperate").hidden = !operate;
  if (operate) $("rOperate").href = `${state.config.operateUrl}/processes/${ret.processInstanceKey}`;
}

// ---------- Photos on returns (Camunda document store) ----------

const MAX_PHOTOS = 5;

function renderReturnPhotos(ret, photos) {
  const open = !RETURN_FINAL.has(ret.status);
  // Re-rendered every 3 s: keep the images if the list didn't change, so they don't flicker
  const key = ret.returnId + ":" + open + ":" + photos.map((p) => p.photoId).join(",");
  $("rPhotoCount").textContent = photos.length ? `(${photos.length} of ${MAX_PHOTOS})` : "";
  $("rPhotoAdd").hidden = !open || photos.length >= MAX_PHOTOS;
  $("rPhotoNote").hidden = photos.length === 0 && !open;
  if ($("rPhotos").dataset.key === key) return;
  $("rPhotos").dataset.key = key;
  $("rPhotos").innerHTML = photos.length
    ? photos.map((p) => `
      <figure class="photo">
        <a href="${escapeHtml(p.url)}" target="_blank" rel="noopener"><img src="${escapeHtml(p.url)}" alt="${escapeHtml(p.fileName)}" loading="lazy"></a>
        <figcaption>
          <span title="${escapeHtml(p.documentId)}">${escapeHtml(p.fileName)} · ${Math.max(1, Math.round(p.size / 1024))} KB</span>
          ${open ? `<button type="button" class="link danger" data-photo="${escapeHtml(p.photoId)}">Remove</button>` : ""}
        </figcaption>
      </figure>`).join("")
    : `<p class="small muted">${open ? "No photos yet." : "No photos."}</p>`;
  $("rPhotos").querySelectorAll("img").forEach((img) => img.addEventListener("error", () => {
    img.closest("figure").classList.add("gone");
    img.replaceWith(Object.assign(document.createElement("span"), {
      className: "small muted", textContent: "No longer in Camunda's document store" }));
  }));
  $("rPhotos").querySelectorAll("[data-photo]").forEach((b) => b.addEventListener("click", () => removePhoto(b.dataset.photo)));
}

async function uploadPhotos(returnId, files) {
  const errors = [];
  for (const file of files) {
    const data = new FormData();
    data.append("file", file);
    const response = await fetch(new URL(`/returns/${encodeURIComponent(returnId)}/photos`, location.origin),
      { method: "POST", headers: { Accept: "application/json" }, body: data });
    if (!response.ok) {
      const text = await response.text();
      let detail = `HTTP ${response.status}`;
      try { detail = JSON.parse(text).detail || detail; } catch { /* not JSON */ }
      errors.push(`${file.name}: ${response.status === 413 ? "larger than 5 MB" : detail}`);
    }
  }
  return errors;
}

async function addPhotos(files) {
  const id = state.returnId;
  if (!id || !files.length) return;
  $("rPhotoAdd").classList.add("busy");
  try {
    const errors = await uploadPhotos(id, files);
    if (errors.length) toast(errors.join("; "), true);
    else toast(files.length === 1 ? "Photo added" : `${files.length} photos added`);
    if (state.returnId === id) selectReturn(id);
  } finally {
    $("rPhotoAdd").classList.remove("busy");
    $("rPhotoInput").value = "";
  }
}

async function removePhoto(photoId) {
  const id = state.returnId;
  if (!confirm("Remove this photo? It is deleted from Camunda's document store.")) return;
  try {
    await api(`/returns/${encodeURIComponent(id)}/photos/${encodeURIComponent(photoId)}`, { method: "DELETE" });
    toast("Photo removed");
    if (state.returnId === id) selectReturn(id);
  } catch (e) {
    toast(e.message, true);
  }
}

function openReturnDialog() {
  const order = state.detail && state.detail.order;
  if (!order) return;
  const form = $("returnForm");
  form.reason.value = "CHANGED_MIND";
  form.comment.value = "";
  form.photos.value = "";
  $("returnDialogInfo").textContent = `Order ${order.orderId} · ${eur.format(order.amount)} · ${order.customerEmail}`;
  $("returnErrors").hidden = true;
  $("returnDialog").showModal();
  form.reason.focus();
}

async function submitReturn(event) {
  event.preventDefault();
  const orderId = state.selectedId;
  const form = $("returnForm");
  const button = $("submitReturn");
  button.disabled = true;
  try {
    const ret = await api(`/orders/${encodeURIComponent(orderId)}/returns`, {
      method: "POST", body: { reason: form.reason.value, comment: form.comment.value.trim() },
    });
    const files = [...form.photos.files].slice(0, MAX_PHOTOS);
    const photoErrors = files.length ? await uploadPhotos(ret.returnId, files) : [];
    $("returnDialog").close();
    toast(`Return ${ret.returnId} requested: a return label is on its way to the customer` +
      (files.length ? ` (${files.length - photoErrors.length} of ${files.length} photos attached)` : ""), photoErrors.length > 0);
    await refresh();
    selectReturn(ret.returnId);
  } catch (e) {
    showErrors("returnErrors", e.data && e.data.errors
      ? Object.entries(e.data.errors).map(([f, m]) => `${f}: ${m}`) : [e.message]);
  } finally {
    button.disabled = false;
  }
}

function inspectReturn(accepted) {
  const id = state.returnId;
  const condition = $("rCondition").value;
  const button = accepted ? $("btnAcceptReturn") : $("btnRejectReturn");
  runAction(button, accepted ? "Refunding…" : "Rejecting…",
    () => api(`/returns/${encodeURIComponent(id)}/inspection`, {
      method: "POST", body: { accepted, condition, note: $("rNote").value.trim() },
    }),
    accepted
      ? `${id} accepted: refund${condition === "DAMAGED" ? " (item not restocked: damaged)" : " and restock"} start now`
      : `${id} rejected: the customer is told`)
    .then(() => { $("rNote").value = ""; });
}

// ---------- Support cases (ad-hoc sub-process) ----------

/** The order's support case button: opens the running case, or a new one. */
function renderOrderSupport(order) {
  const open = state.cases.find((c) => c.orderId === order.orderId && c.status !== "CLOSED");
  const button = $("btnSupportCase");
  button.hidden = false;
  button.textContent = open ? `Support case ${open.caseId}` : "Open support case";
  button.dataset.case = open ? open.caseId : "";
  button.title = open ? "Show the open support case of this order" : "The customer complained: start the support-case process";
}

function renderCases() {
  $("casesEmpty").hidden = state.cases.length > 0;
  $("caseRows").innerHTML = state.cases.map((c) => `
    <tr data-case="${escapeHtml(c.caseId)}" tabindex="0" class="${c.caseId === state.caseId ? "selected" : ""}">
      <td><span class="order-id">${escapeHtml(c.caseId)}</span></td>
      <td><span class="order-id">${escapeHtml(c.orderId)}</span></td>
      <td>${escapeHtml(TOPICS[c.topic] || c.topic)}${c.handler === "CLAUDE" ? ` <span class="tag" title="Claude picks the steps (support-case-ai)">Claude</span>` : ""}</td>
      <td>${badge(c.status, CASE_STATUS)}</td>
      <td title="${escapeHtml(c.createdAt)}">${escapeHtml(ago(c.createdAt))}</td>
    </tr>`).join("");
}

function selectCase(caseId) {
  showView("support");
  if (state.caseId !== caseId) {
    ["cRefund", "cGiftCard", "cReplacementNote", "cResolution", "cCallNote"].forEach((id) => { $(id).value = ""; });
  }
  state.caseId = caseId;
  state.caseDetail = null;
  renderCases();
  $("cPlaceholder").hidden = true;
  $("cBody").hidden = false;
  $("cCaseId").textContent = caseId;
  $("cMeta").textContent = "Loading…";
  api(`/support-cases/${encodeURIComponent(caseId)}`)
    .then((d) => { if (state.caseId === caseId) { state.caseDetail = d; renderCaseDetail(); } })
    .catch((e) => toast(e.message, true));
}

function renderCaseDetail() {
  const { case: c, steps, limits, process } = state.caseDetail;
  const active = process.activeSteps || [];
  const open = c.status === "OPEN";
  const claude = c.handler === "CLAUDE";

  $("cCaseId").textContent = c.caseId;
  $("cStatus").outerHTML = badge(c.status, CASE_STATUS).replace("<span ", '<span id="cStatus" ');
  $("cMeta").textContent = `${TOPICS[c.topic] || c.topic} · order ${c.orderId} · opened ${ago(c.createdAt)}` +
    (claude ? " · handled by Claude" : "") + (c.processInstanceKey ? ` · instance ${c.processInstanceKey}` : "");
  $("cDescription").textContent = c.description;

  // The call back is a user task: show it once Camunda has created it
  $("cCall").hidden = !(open && limits.callOpen && active.some((s) => s.elementId === CALL_STEP));
  // Claude's AI Agent sub-process picks the steps: nothing to pick here, only calls to log
  $("cPick").hidden = !open || claude;
  $("cClaude").hidden = !claude;
  if (claude) {
    $("cClaudeNote").textContent = !open
      ? "Claude finished: its answer to the customer is the resolution below. The steps it took and its reasons are listed under “Steps taken”."
      : limits.callOpen
        ? "Claude asked for a call and waits for what you agree with the customer."
        : "Claude is working: it looks the case up, calls its tools and decides what's next. Each step shows Claude's reason.";
  }
  const refundable = Number(limits.refundable);
  $("cRefundNote").textContent = refundable > 0
    ? `Up to ${eur.format(refundable)} can still be refunded (what was paid, less a return's refund and earlier refunds).`
    : "Nothing left to refund: the order isn't paid, or was refunded in full.";
  $("btnStepRefund").disabled = refundable <= 0;
  $("cRefund").max = refundable > 0 ? String(refundable) : "";
  const giftLeft = Number(limits.giftCardLeft);
  $("cGiftCardNote").textContent = giftLeft > 0
    ? `Up to ${eur.format(giftLeft)} more in goodwill gift cards for this case.`
    : "The goodwill limit of this case is used up.";
  $("btnStepGiftCard").disabled = giftLeft <= 0;
  $("cGiftCard").max = giftLeft > 0 ? String(giftLeft) : "";
  $("btnStepReplacement").disabled = !limits.canReplace;
  $("btnStepReplacement").title = limits.canReplace ? "Activates “Send replacement”" : "The order hasn't shipped";
  $("btnStepCallback").disabled = limits.callOpen;
  $("btnStepCallback").title = limits.callOpen ? "A call back is already waiting" : "Activates the “Call the customer” user task";

  const incidents = process.incidents || [];
  $("cIncidents").hidden = incidents.length === 0;
  $("cIncidents").innerHTML = incidents.map((i) => `
    <strong>Incident in ${escapeHtml(i.process)} at ${escapeHtml(i.elementId)}</strong>
    <p>${escapeHtml(i.errorMessage || i.errorType)}</p>`).join("") +
    (incidents.length ? `<p>Fix the cause, then retry it in Operate.</p>` : "");

  let running;
  if (!process.available) {
    running = `<li class="done"><span class="pulse"></span>${escapeHtml(process.note || "Status not available yet")}</li>`;
  } else if (active.length) {
    running = active.map((s) => `<li><span class="pulse"></span>${escapeHtml(s.elementName || s.elementId)}
      ${s.type === "AD_HOC_SUB_PROCESS" ? `<span class="proc">${claude ? "Claude is deciding" : "waiting for the agent"}</span>` : ""}</li>`).join("");
  } else {
    const text = process.state === "COMPLETED" ? "Process finished" : process.state === "TERMINATED" ? "Process stopped" : "Between steps…";
    running = `<li class="done"><span class="pulse"></span>${escapeHtml(text)}</li>`;
  }
  $("cSteps").innerHTML = running;

  $("cActions").innerHTML = steps.length ? steps.map((s) => `
    <li>
      <span>${escapeHtml(STEP_KINDS[s.kind] || s.kind)}${s.amount != null ? ` · ${escapeHtml(eur.format(s.amount))}` : ""}
        ${s.note && s.kind !== "CLOSE" ? `<span class="why">${escapeHtml(s.note)}</span>` : ""}
        ${s.result ? `<span class="step-result">→ ${escapeHtml(s.result)}</span>` : ""}</span>
      ${badge(s.status, STEP_STATUS)}
    </li>`).join("") : `<li class="muted">No steps yet</li>`;

  const facts = [
    ["Customer", c.customerEmail],
    ["Resolution", c.resolution],
    ["Closed", c.closedAt ? ago(c.closedAt) : null],
    ["Last message", c.lastNotification],
    ["Updated", ago(c.updatedAt)],
  ].filter(([, v]) => v);
  $("cFacts").innerHTML = facts.map(([k, v]) => `<dt>${escapeHtml(k)}</dt><dd>${k === "Customer" ? customerLink(v) : escapeHtml(v)}</dd>`).join("");

  const operate = state.config && c.processInstanceKey;
  $("cOperate").hidden = !operate;
  if (operate) $("cOperate").href = `${state.config.operateUrl}/processes/${c.processInstanceKey}`;
}

function openCaseDialog() {
  const order = state.detail && state.detail.order;
  if (!order) return;
  const existing = $("btnSupportCase").dataset.case;
  if (existing) { selectCase(existing); return; }
  const form = $("caseForm");
  form.topic.value = "DAMAGED_ITEM";
  form.description.value = "";
  form.claude.checked = false;
  $("caseDialogInfo").textContent = `Order ${order.orderId} · ${eur.format(toPay(order))} · ${order.customerEmail} · ${order.status}`;
  $("caseErrors").hidden = true;
  $("caseDialog").showModal();
  form.description.focus();
}

async function submitCase(event) {
  event.preventDefault();
  const orderId = state.selectedId;
  const form = $("caseForm");
  const button = $("submitCase");
  button.disabled = true;
  try {
    const c = await api(`/orders/${encodeURIComponent(orderId)}/support-cases`, {
      method: "POST",
      body: { topic: form.topic.value, description: form.description.value.trim(), handler: form.claude.checked ? "CLAUDE" : "PERSON" },
    });
    $("caseDialog").close();
    toast(`Case ${c.caseId} opened${c.handler === "CLAUDE" ? ": Claude is on it"
      : c.topic === "LATE_DELIVERY" ? ": a call back starts by itself" : ""}`);
    await refresh();
    selectCase(c.caseId);
  } catch (e) {
    showErrors("caseErrors", e.data && e.data.errors
      ? Object.entries(e.data.errors).map(([f, m]) => `${f}: ${m}`) : [e.message]);
  } finally {
    button.disabled = false;
  }
}

/** Starts a step: the app records it and activates the matching activity of the ad-hoc sub-process. */
function startStep(button, kind) {
  const id = state.caseId;
  const body = { kind };
  if (kind === "REFUND") body.amount = Number($("cRefund").value);
  if (kind === "GIFT_CARD") body.amount = Number($("cGiftCard").value);
  if (kind === "REPLACEMENT") body.note = $("cReplacementNote").value.trim();
  if (kind === "CLOSE") body.note = $("cResolution").value.trim();
  if ((kind === "REFUND" || kind === "GIFT_CARD") && !(body.amount > 0)) { toast("Enter an amount above 0", true); return; }
  if (kind === "CLOSE" && !body.note) { toast("Say how the case was resolved before closing it", true); $("cResolution").focus(); return; }
  const done = {
    REFUND: `Refund of ${eur.format(body.amount || 0)} started`,
    GIFT_CARD: `Gift card of ${eur.format(body.amount || 0)} on its way`,
    REPLACEMENT: "Replacement started",
    CALLBACK: "Call back scheduled: a user task for group “support”",
    CLOSE: `${id} closing: anything still waiting is cancelled`,
  }[kind];
  runAction(button, "Starting…", () => api(`/support-cases/${encodeURIComponent(id)}/steps`, { method: "POST", body }), done)
    .then(() => {
      if (kind === "REFUND") $("cRefund").value = "";
      if (kind === "GIFT_CARD") $("cGiftCard").value = "";
      if (kind === "REPLACEMENT") $("cReplacementNote").value = "";
    });
}

function logCall() {
  const id = state.caseId;
  const note = $("cCallNote").value.trim();
  if (!note) { toast("Write down what was agreed", true); $("cCallNote").focus(); return; }
  runAction($("btnLogCall"), "Saving…",
    () => api(`/support-cases/${encodeURIComponent(id)}/call`, { method: "POST", body: { note } }),
    "Call logged: the user task is complete")
    .then(() => { $("cCallNote").value = ""; });
}

// ---------- Repairs (process instance modification) ----------

function loadRepair(orderId) {
  api(`/orders/${encodeURIComponent(orderId)}/repair`)
    .then((r) => { if (state.selectedId === orderId) { state.repair = r; renderRepair(); } })
    .catch(() => {});
}

function repairLogHtml(entries, withOrder) {
  return entries.map((e) => `
    <li>
      <strong>${escapeHtml(REPAIR_LABEL[e.action] || e.action)}</strong>
      ${withOrder && e.orderId ? `<button type="button" class="link" data-order="${escapeHtml(e.orderId)}">${escapeHtml(e.orderId)}</button>`
        : withOrder ? `<span class="order-id">${escapeHtml(e.processId)} ${escapeHtml(e.processInstanceKey)}</span>` : ""}
      <span class="why">${escapeHtml(e.detail)}</span>
      <span class="when" title="${escapeHtml(e.createdAt)}">${escapeHtml(e.operator)} · ${escapeHtml(ago(e.createdAt))}</span>
    </li>`).join("");
}

function renderRepair() {
  const r = state.repair;
  const options = (r && r.options) || [];
  const history = (r && r.history) || [];
  $("dRepair").hidden = options.length === 0 && history.length === 0;
  if ($("dRepair").hidden) return;
  const info = [];
  if (r.version) info.push(`Runs on order-process version ${r.version}${r.version < r.latestVersion ? ` (newest: ${r.latestVersion})` : " (the newest)"}.`);
  if (r.incident) info.push(`"Ship order" failed: ${r.incident}.`);
  if (!options.length) info.push("Nothing to repair right now.");
  $("dRepairInfo").textContent = info.join(" ");
  $("dRepairOptions").innerHTML = options.map((o) => `
    <button type="button" data-repair="${escapeHtml(o.action)}" title="${escapeHtml(o.description)}">${escapeHtml(o.label)}</button>`).join("");
  $("dRepairLog").innerHTML = repairLogHtml(history, false);
}

function runRepair(button, action) {
  const id = state.selectedId;
  if (!confirm(REPAIR_CONFIRM[action] || "Carry out this repair?")) return;
  runAction(button, "Working…",
    () => api(`/orders/${encodeURIComponent(id)}/repair`, { method: "POST", body: { action } }),
    `${id}: ${(REPAIR_LABEL[action] || action).toLowerCase()}`)
    .then(() => { loadRepair(id); setTimeout(() => loadRepair(id), 1500); });
}

// ---------- Ops: process versions (migration) and the operator log ----------

function loadOps() {
  Promise.all([api("/ops/processes"), api("/ops/log?limit=30")])
    .then(([processes, log]) => { state.ops = processes; state.opsLog = log.entries; renderOps(); fillFindProcesses(); })
    .catch((e) => toast(e.message, true));
  loadAlerts();
  loadModelCheck();
  loadBlocklist();
  loadActivity();
  loadWebhooks();
  loadDigests();
  loadBulk();
  loadJobs();
  loadMessages();
  loadOutbox();
  loadCluster();
  loadTimers();
  loadSlowSteps();
  loadIncidents();
  loadResources();
  if (!state.ratesDirty) loadRates();
}

// ---------- Inventory: stock history ----------

const MOVEMENT = {
  CREATED: "Product created", RESERVED: "Reserved for an order", RELEASED: "Put back, the order didn't go through",
  RETURNED: "Returned item back on the shelf", DELIVERED: "Supplier delivered", CORRECTED: "Corrected by hand", QUARANTINED: "Recalled, moved to quarantine",
};

function openStockHistory(sku) {
  $("stockDialogTitle").textContent = `Stock history of ${sku}`;
  $("stockBody").innerHTML = `<p class="muted small">Loading…</p>`;
  if (!$("stockDialog").open) $("stockDialog").showModal();
  api(`/inventory/${encodeURIComponent(sku)}/movements?limit=100`).then(renderStockHistory)
    .catch((e) => { $("stockBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderStockHistory(h) {
  const n = (v) => count.format(v);
  const first = h.movements[h.movements.length - 1];
  const reference = (m) => (!m.reference ? "" : m.reference.startsWith("ORD-") || state.orders.some((o) => o.orderId === m.reference)
    ? `<button type="button" class="link" data-stock-order="${escapeHtml(m.reference)}">${escapeHtml(m.reference)}</button>` : escapeHtml(m.reference));
  // The history began with this feature: what the stock was before has no entry
  const earlier = first && h.total === h.movements.length && first.kind !== "CREATED" ? `<p class="muted small">The history starts here; the product had ${n(first.stockBefore)} units then.</p>` : "";
  $("stockBody").innerHTML = `
    <p class="small"><strong>${escapeHtml(h.name)}</strong>: ${n(h.stock)} in stock now. ${h.total ? `${n(h.total)} change${h.total === 1 ? "" : "s"} recorded${h.total > h.movements.length ? `, the latest ${n(h.movements.length)} shown` : ""}.` : "No change recorded yet."}</p>
    ${h.movements.length ? `<div class="table-wrap"><table class="movements">
      <thead><tr><th>When</th><th>What</th><th class="num">Change</th><th class="num">Stock after</th></tr></thead>
      <tbody>${h.movements.map((m) => `
        <tr><td title="${escapeHtml(m.at)}">${escapeHtml(dateTime.format(new Date(m.at)))}</td>
          <td>${escapeHtml(MOVEMENT[m.kind] || m.kind)}${m.reference ? `<span class="sub">${reference(m)}</span>` : ""}${m.quarantined ? `<span class="sub">${n(m.quarantined)} to quarantine</span>` : ""}</td>
          <td class="num">${m.change > 0 ? "+" : m.change < 0 ? "−" : ""}${n(Math.abs(m.change))}</td><td class="num">${n(m.stockAfter)}</td></tr>`).join("")}</tbody></table></div>` : ""}${earlier}`;
}

// ---------- Inventory: product demand ----------

function loadDemand() {
  const days = $("demandDays").value;
  api(`/inventory/demand?days=${days}`).then((r) => { if ($("demandDays").value === days) renderDemand(r); })
    .catch((e) => { $("demandBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function stockRange(p) {
  if (p.recalled) return `<span class="badge bad">recalled</span>`;
  if (p.daysLeft == null) return `<span class="muted">–</span>`;
  if (p.stock === 0) return `<span class="badge bad">none left</span>`;
  const text = p.daysLeft < 1 ? "under a day" : p.daysLeft > 365 ? "over a year" : `${count.format(p.daysLeft)} days`;
  return p.daysLeft < 7 ? `<span class="badge warn">${text}</span>` : text;
}

function renderDemand(r) {
  if (!r.products.length) { $("demandBody").innerHTML = `<p class="muted small">No orders in this time.</p>`; return; }
  const most = Math.max(1, ...r.products.map((p) => p.sold + p.open + p.missed));
  const bar = (units, css) => (units ? `<i class="${css}" data-width="${(units / most) * 100}"></i>` : "");
  $("demandBody").innerHTML = `
    <p class="small">${count.format(r.sold)} units shipped, ${count.format(r.missed)} missed for lack of stock, ${count.format(r.returned)} of the shipped ones came back. Rates are per day over ${count.format(r.days)} day${r.days === 1 ? "" : "s"}.</p>
    <p class="small tp-legend"><span><i class="tp-started"></i>shipped or reserved</span><span><i class="tp-cancelled"></i>missed for lack of stock</span></p>
    <div class="table-wrap"><table>
      <thead><tr><th>Product</th><th>Units asked for</th><th class="num">Shipped</th><th class="num">Reserved</th><th class="num">Missed</th><th class="num">Returned</th><th class="num">Per day</th><th class="num">In stock</th><th>Stock lasts</th></tr></thead>
      <tbody>${r.products.map((p) => `
        <tr><td>${escapeHtml(p.name)}<span class="sub">${escapeHtml(p.sku)} · ${count.format(p.orders)} order${p.orders === 1 ? "" : "s"}</span></td>
          <td class="bar-cell"><div class="bar" aria-hidden="true">${bar(p.sold + p.open, "sold")}${bar(p.missed, "missed")}</div></td>
          <td class="num">${count.format(p.sold)}</td><td class="num">${count.format(p.open)}</td><td class="num">${count.format(p.missed)}</td>
          <td class="num">${count.format(p.returned)}</td><td class="num">${count.format(p.perDay)}</td><td class="num">${count.format(p.stock)}</td>
          <td>${stockRange(p)}</td></tr>`).join("")}</tbody></table></div>
    ${r.more ? `<p class="muted small">and ${count.format(r.more)} more products, less asked for</p>` : ""}`;
  // Set from script: the content security policy ignores style attributes in markup
  $("demandBody").querySelectorAll("[data-width]").forEach((i) => { i.style.width = `${i.dataset.width}%`; });
}

// ---------- Order details: delivery forecast ----------

// Asks Camunda for the history of hundreds of orders: once per change of the order, and every 30 seconds while it waits
function loadForecast(order) {
  const key = `${order.orderId}|${order.updatedAt}|${(state.detail.process.activeSteps || []).map((s) => s.elementId).join()}|${Math.floor(Date.now() / 30000)}`;
  if (state.forecastKey === key) return;
  state.forecastKey = key;
  const line = $("dForecast");
  if (line.dataset.order !== order.orderId) line.hidden = true;
  if (FINAL.has(order.status)) { line.hidden = true; return; }
  api(`/orders/${encodeURIComponent(order.orderId)}/forecast`).then((f) => {
    if (state.selectedId !== order.orderId) return;
    line.dataset.order = order.orderId;
    line.hidden = !f.step;
    if (f.step) line.innerHTML = forecastText(f);
  }).catch(() => { if (state.selectedId === order.orderId) line.hidden = true; });
}

function forecastText(f) {
  if (!f.available) return `<strong>No delivery forecast.</strong> <span class="muted">${escapeHtml(f.message)}</span>`;
  const basis = `<span class="muted">Of ${count.format(f.basedOn)} earlier orders that were at "${escapeHtml(f.step)}" this long, ${count.format(f.delivered)} were delivered.</span>`;
  const stopped = f.incident ? ` <span class="bad-text">It stands still until its incident is resolved.</span>` : "";
  if (!f.likelyAt) return `<strong>Delivery is unlikely.</strong> ${basis}${stopped}`;
  // Seconds are no use to a reader; a moment from now is
  const when = (at) => (new Date(at) - Date.now() < 60000 ? "within a minute" : new Date(at) - Date.now() < 86400000 ? ago(at) : dateTime.format(new Date(at)));
  return `<strong>Likely delivered ${escapeHtml(when(f.likelyAt))}</strong>${when(f.lateAt) === when(f.likelyAt) ? "" : `, nine in ten ${escapeHtml(when(f.lateAt))}`}. ${basis}${stopped}`;
}

// ---------- Order details: compare with another order ----------

function fillCompareOrders() {
  if (!$("dCompare").open) return;
  $("compareOrders").innerHTML = state.orders.filter((o) => o.orderId !== state.selectedId).slice(0, 100)
    .map((o) => `<option value="${escapeHtml(o.orderId)}">${escapeHtml(o.customerEmail)}, ${escapeHtml(eur.format(o.amount))}</option>`).join("");
}

function compareOrders(e) {
  e.preventDefault();
  const id = state.selectedId;
  const other = $("compareWith").value.trim().toUpperCase();
  if (!id || !other) { $("compareWith").focus(); return; }
  $("dCompareBody").innerHTML = `<p class="muted small">Loading…</p>`;
  api(`/orders/${encodeURIComponent(id)}/compare/${encodeURIComponent(other)}`)
    .then((c) => { if (state.selectedId === id) renderComparison(c); })
    .catch((err) => { if (state.selectedId === id) $("dCompareBody").innerHTML = `<p class="small bad-text">${escapeHtml(err.message)}</p>`; });
}

function renderComparison(c) {
  const value = (v) => (v == null ? `<span class="muted">none</span>` : escapeHtml(v));
  const head = (s) => `${escapeHtml(s.orderId)}<span class="sub">v${escapeHtml(s.version)}, ${s.running ? "running for" : "took"} ${duration(s.durationMs)}</span>`;
  const cell = (at) => (at ? `${duration(at.durationMs)}${at.incident ? ` <span class="badge bad">incident</span>` : ""}${at.state === "TERMINATED" ? ` <span class="badge warn">cancelled</span>` : at.state === "ACTIVE" ? ` <span class="badge info">now</span>` : ""}` : `<span class="muted">not run</span>`);
  const split = c.splitAt ? `They part at <strong>${escapeHtml(c.splitAt)}</strong>: ${count.format(c.onlyLeft)} step${c.onlyLeft === 1 ? "" : "s"} only here, ${count.format(c.onlyRight)} only in ${escapeHtml(c.right.orderId)}.` : "Both went through the same steps.";
  const gaps = c.slowerOrFaster.length ? ` Largest time differences: ${c.slowerOrFaster.map((r) => `${escapeHtml(r.name)} (${duration(r.left.durationMs)} and ${duration(r.right.durationMs)})`).join(", ")}.` : "";
  $("dCompareBody").innerHTML = `
    <p class="small">${split}${gaps}${c.left.truncated || c.right.truncated ? ' <span class="bad-text">Very long history: only the first 1000 entries per instance were read.</span>' : ""}</p>
    ${c.differences.length ? `<div class="table-wrap"><table class="compare"><thead><tr><th>Different in the order</th><th>${escapeHtml(c.left.orderId)}</th><th>${escapeHtml(c.right.orderId)}</th></tr></thead>
      <tbody>${c.differences.map((d) => `<tr><td>${escapeHtml(d.what)}</td><td>${value(d.left)}</td><td>${value(d.right)}</td></tr>`).join("")}</tbody></table></div>` : ""}
    <div class="table-wrap"><table class="compare"><thead><tr><th>Step</th><th>${head(c.left)}</th><th>${head(c.right)}</th></tr></thead>
      <tbody>${c.rows.map((r) => `<tr class="${r.left && r.right ? "" : "one-side"}"><td>${escapeHtml(r.name)}${r.times > 1 ? ` <span class="muted">(${count.format(r.times)}.)</span>` : ""}</td><td>${cell(r.left)}</td><td>${cell(r.right)}</td></tr>`).join("")}</tbody></table></div>`;
}

// ---------- Ops: model check ----------

const MC_SEVERITY = { ERROR: ["error", "bad"], WARNING: ["warning", "warn"], INFO: ["note", ""] };

function loadModelCheck() {
  const severity = $("mcSeverity").value;
  api(`/ops/model-check${severity ? `?severity=${severity}` : ""}`).then((r) => { if ($("mcSeverity").value === severity) renderModelCheck(r); })
    .catch((e) => { $("mcBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderModelCheck(r) {
  const n = (v) => count.format(v);
  const c = r.counts;
  $("mcBody").innerHTML = `
    <p class="small">${n(r.files.length)} BPMN files with ${n(r.processes)} processes, ${n(r.decisions)} decisions, ${n(r.workers)} job workers:
      ${c.ERROR ? `<span class="badge bad">${n(c.ERROR)} error${c.ERROR === 1 ? "" : "s"}</span>` : '<span class="badge ok">no errors</span>'}
      ${n(c.WARNING)} warning${c.WARNING === 1 ? "" : "s"}, ${n(c.INFO)} note${c.INFO === 1 ? "" : "s"}.</p>
    ${r.findings.length ? `<div class="table-wrap"><table class="small">
      <thead><tr><th></th><th>Where</th><th>What</th></tr></thead>
      <tbody>${r.findings.map((f) => {
        const [label, tone] = MC_SEVERITY[f.severity] || [f.severity, ""];
        return `<tr><td><span class="badge ${tone}">${label}</span></td>
          <td>${f.processId ? `<code>${escapeHtml(f.processId)}</code>` : f.file ? `<code>${escapeHtml(f.file)}</code>` : "job workers"}${f.elementId ? `<span class="sub">${escapeHtml(f.elementName || f.elementId)}${f.elementName ? ` (${escapeHtml(f.elementId)})` : ""}</span>` : ""}</td>
          <td>${escapeHtml(f.message)}<span class="sub">${escapeHtml(f.rule)}</span></td></tr>`;
      }).join("")}</tbody></table></div>` : '<p class="muted small">Nothing to show.</p>'}`;
}

// ---------- Ops: fraud blocklist ----------

// ---------- Daily digest ----------

function loadDigests() {
  api("/ops/digests?limit=4").then(renderDigests)
    .catch((e) => { $("dgBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderDigests(r) {
  if (!r.digests.length) { $("dgBody").innerHTML = `<p class="muted small">No digest yet: the first comes ${escapeHtml(r.schedule)}, or press "Send digest now".</p>`; return; }
  const n = (v) => count.format(v);
  const fig = (label, v, bad) => `<div class="dg-fig"><span class="dg-num${bad && v > 0 ? " bad-text" : ""}">${n(v)}</span><span class="muted small">${label}</span></div>`;
  const [d, ...older] = r.digests;
  const f = d.figures;
  $("dgBody").innerHTML = `<p class="small"><strong>${escapeHtml(d.digestId)}</strong>
      <span class="badge ${d.attention.length ? "warn" : "ok"}">${d.attention.length ? "needs attention" : "all quiet"}</span>
      <span class="muted">${escapeHtml(d.trigger === "REQUESTED" ? `requested by ${d.requestedBy || "someone"}` : "scheduled")} · since ${escapeHtml(ago(d.periodFrom))} · ${d.sentAt ? `sent to ${escapeHtml(d.sentTo)}` : "not sent yet"}</span></p>
    <div class="dg-figs">${fig("orders placed", f.ordersPlaced)}${fig("completed", f.ordersCompleted)}${fig("failed", f.ordersFailed, true)}${fig("running now", f.ordersRunning)}
      ${fig("open incidents", f.openIncidents, true)}${fig("open user tasks", f.tasksOpen)}${fig("overdue tasks", f.tasksOverdue, true)}${fig("products low", f.productsLow, true)}</div>
    ${d.attention.length ? `<ul class="small">${d.attention.map((a) => `<li>${escapeHtml(a)}</li>`).join("")}</ul>` : ""}
    ${older.length ? `<p class="muted small">Earlier: ${older.map((o) => `${escapeHtml(o.digestId)} (${escapeHtml(ago(o.periodTo))}, ${o.attention.length ? `${n(o.attention.length)} to act on` : "quiet"})`).join(" · ")}</p>` : ""}`;
}

function sendDigestNow() {
  $("dgNow").disabled = true;
  api("/ops/digests", { method: "POST" })
    .then(() => { toast("Digest requested: it shows here in a few seconds"); setTimeout(loadDigests, 3000); })
    .catch((e) => toast(e.message, true))
    .finally(() => { $("dgNow").disabled = false; });
}

// ---------- Stock counts ----------

const SC_STATUS = { COUNTING: ["counting", "info"], WAITING_APPROVAL: ["waits for a manager", "warn"], CORRECTING: ["correcting", "info"],
  CORRECTED: ["corrected", "ok"], MATCHED: ["matched", "ok"], REJECTED: ["corrections rejected", ""], EXPIRED: ["expired", "bad"] };

function loadStockCounts() {
  api("/stock-counts?limit=4").then(renderStockCounts)
    .catch((e) => { $("scBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderStockCounts(list) {
  if (!list.length) { $("scBody").innerHTML = `<p class="muted small">No stock count yet.</p>`; return; }
  const n = (v) => count.format(v);
  const diff = (d) => (d == null ? "" : d === 0 ? '<span class="muted">±0</span>' : `<span class="badge ${Math.abs(d) >= 5 ? "warn" : ""}">${d > 0 ? "+" : "−"}${n(Math.abs(d))}</span>`);
  $("scBody").innerHTML = list.map((c, i) => {
    const [label, tone] = SC_STATUS[c.status] || [c.status, ""];
    const open = c.status === "COUNTING" || c.status === "WAITING_APPROVAL" || i === 0;
    return `<details class="sc-count"${open ? " open" : ""}><summary><strong>${escapeHtml(c.countId)}</strong> <span class="badge ${tone}">${label}</span>
        <span class="muted small">${n(c.counted)} of ${n(c.lines.length)} counted · ${n(c.differences)} difference${c.differences === 1 ? "" : "s"} · ${escapeHtml(ago(c.createdAt))}${c.decidedBy ? ` · decided by ${escapeHtml(c.decidedBy)}` : ""}</span></summary>
      ${c.status === "WAITING_APPROVAL" ? `<p class="small">A difference of 5 or more: <button type="button" data-sc-decide="${escapeHtml(c.countId)}" data-approved="true" title="Completes the Approve the corrections user task with approved = true: the stock of each product is changed by its difference">Approve corrections</button> <button type="button" data-sc-decide="${escapeHtml(c.countId)}" data-approved="false" title="Completes the Approve the corrections user task with approved = false: the stock stays as it is">Reject</button></p>` : ""}
      <div class="table-wrap"><table class="small"><thead><tr><th>Product</th><th class="num" title="The stock the app had when the shelf was counted">Books</th><th class="num" title="What was found on the shelf">Counted</th><th class="num" title="Counted minus books. 5 or more (up or down) needs a manager">Difference</th><th class="num" title="The stock now, after any corrections and orders since the count">Stock now</th></tr></thead>
      <tbody>${c.lines.map((l) => `<tr><td>${escapeHtml(l.name)}<span class="sub">${escapeHtml(l.sku)}</span></td>
        <td class="num">${l.books == null ? "–" : n(l.books)}</td>
        <td class="num">${l.counted != null ? n(l.counted) : c.status === "COUNTING"
          ? `<span class="sc-entry"><input type="number" min="0" max="1000000" inputmode="numeric" aria-label="Counted ${escapeHtml(l.sku)}" data-sc-input="${escapeHtml(l.sku)}"><button type="button" data-sc-count="${escapeHtml(c.countId)}" data-sku="${escapeHtml(l.sku)}" title="Completes this product's Count the shelf task with the number you typed">Save</button></span>` : "–"}</td>
        <td class="num">${diff(l.difference)}${l.corrected ? '<span class="sub">corrected</span>' : ""}</td><td class="num">${n(l.stockNow)}</td></tr>`).join("")}</tbody></table></div></details>`;
  }).join("");
}

async function startStockCount(event) {
  event.preventDefault();
  const skus = $("scSkus").value.split(",").map((s) => s.trim()).filter(Boolean);
  try {
    const c = await api("/stock-counts", { method: "POST", body: { skus } });
    $("scSkus").value = "";
    toast(`Stock count ${c.countId} started: ${c.lines.length} shelves to count`);
    setTimeout(loadStockCounts, 1500);
  } catch (e) {
    toast(e.message, true);
  }
}

function stockCountClick(e) {
  const save = e.target.closest("[data-sc-count]");
  if (save) {
    const input = save.parentElement.querySelector("input");
    if (input.value === "" || Number(input.value) < 0) { input.focus(); return; }
    save.disabled = true;
    api(`/stock-counts/${encodeURIComponent(save.dataset.scCount)}/lines/${encodeURIComponent(save.dataset.sku)}`, { method: "POST", body: { counted: Number(input.value) } })
      .then(() => { toast(`${save.dataset.sku} counted`); setTimeout(loadStockCounts, 1500); })
      .catch((err) => { save.disabled = false; toast(err.message, true); });
    return;
  }
  const decide = e.target.closest("[data-sc-decide]");
  if (decide) {
    decide.disabled = true;
    api(`/stock-counts/${encodeURIComponent(decide.dataset.scDecide)}/approval`, { method: "POST", body: { approved: decide.dataset.approved === "true" } })
      .then(() => { toast("Decision sent"); setTimeout(loadStockCounts, 2000); })
      .catch((err) => { decide.disabled = false; toast(err.message, true); });
  }
}

// ---------- Outgoing webhooks ----------

const WH_STATUS = { PENDING: ["trying", "info"], DELIVERED: ["delivered", "ok"], FAILED: ["gave up", "bad"] };

function loadWebhooks() {
  $("whTestUrl").textContent = `${location.origin}/webhook-test/demo?failFirst=2`;
  Promise.all([api("/webhooks"), api("/webhooks/deliveries?limit=15")]).then(([endpoints, deliveries]) => renderWebhooks(endpoints, deliveries))
    .catch((e) => { $("whBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderWebhooks(endpoints, deliveries) {
  const n = (v) => count.format(v || 0);
  const active = endpoints.filter((e) => e.active);
  $("whBody").innerHTML = (active.length ? `<ul class="cust-list">${active.map((e) => `<li>
      <span><code>${escapeHtml(e.url)}</code> <span class="muted small">${e.events.includes("*") ? "all messages" : escapeHtml(e.events.join(", "))}</span></span>
      <span class="small">${n(e.deliveries.DELIVERED)} delivered${e.deliveries.PENDING ? `, ${n(e.deliveries.PENDING)} trying` : ""}${e.deliveries.FAILED ? `, <span class="bad-text">${n(e.deliveries.FAILED)} gave up</span>` : ""}
        <button type="button" class="link" data-wh-stop="${escapeHtml(e.endpointId)}" title="Removes this address: no new messages go to it. Deliveries already started still finish">Stop</button></span></li>`).join("")}</ul>`
      : `<p class="muted small">No webhooks yet.</p>`)
    + (deliveries.length ? `<div class="table-wrap"><table class="small">
      <thead><tr><th title="The message template that was sent">Event</th><th>About</th><th title="delivered, still trying, or failed (gave up)">State</th><th class="num" title="How many POSTs it took. Between attempts the process waits 2, 4, 8… seconds on a timer">Attempts</th><th title="The HTTP status code of the last attempt (none when the address could not be reached)">Last answer</th><th>When</th></tr></thead>
      <tbody>${deliveries.map((d) => { const [label, tone] = WH_STATUS[d.status]; return `<tr>
        <td><code>${escapeHtml(d.event)}</code></td>
        <td>${d.subjectType === "ORDER" ? `<button type="button" class="link" data-wh-order="${escapeHtml(d.subjectId)}">${escapeHtml(d.subjectId)}</button>` : escapeHtml(d.subjectId)}</td>
        <td><span class="badge ${tone}">${label}</span></td><td class="num">${n(d.attempts)}</td>
        <td>${d.lastStatusCode ? escapeHtml(String(d.lastStatusCode)) : ""}${d.lastError ? `<span class="sub">${escapeHtml(d.lastError)}</span>` : ""}</td>
        <td>${escapeHtml(ago(d.createdAt))}</td></tr>`; }).join("")}</tbody></table></div>` : "");
}

async function addWebhook(event) {
  event.preventDefault();
  const events = $("whEvents").value.split(",").map((s) => s.trim()).filter(Boolean);
  try {
    const e = await api("/webhooks", { method: "POST", body: { url: $("whUrl").value.trim(), events } });
    $("whUrl").value = "";
    $("whEvents").value = "";
    $("whSecret").hidden = false;
    $("whSecret").innerHTML = `Added ${escapeHtml(e.endpointId)}. Its signing secret, shown only now: <code>${escapeHtml(e.secret)}</code>. The receiver checks <code>X-Webhook-Signature: sha256=HMAC-SHA256(secret, body)</code>.`;
    loadWebhooks();
  } catch (err) {
    toast(err.message, true);
  }
}

function webhooksClick(e) {
  const order = e.target.closest("[data-wh-order]");
  if (order) { showView("orders"); select(order.dataset.whOrder); return; }
  const stop = e.target.closest("[data-wh-stop]");
  if (!stop || !confirm("Stop sending to this URL? Deliveries under way still finish.")) return;
  api(`/webhooks/${encodeURIComponent(stop.dataset.whStop)}`, { method: "DELETE" }).then(loadWebhooks).catch((err) => toast(err.message, true));
}

// ---------- Change history ----------

function loadActivity(older) {
  const q = $("actSearch").value.trim(), failed = $("actFailed").checked;
  const key = `${q}|${failed}`;
  const before = older && state.activity ? `&before=${state.activity.at(-1).id}` : "";
  api(`/activity?limit=30&q=${encodeURIComponent(q)}&failed=${failed}${before}`).then((page) => {
    if (`${$("actSearch").value.trim()}|${$("actFailed").checked}` !== key) return;
    state.activity = older ? state.activity.concat(page.entries) : page.entries;
    $("actMore").hidden = !page.more;
    renderActivity();
  }).catch((e) => { $("actBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderActivity() {
  const rows = state.activity;
  if (!rows.length) { $("actBody").innerHTML = `<p class="muted small">No changes${$("actSearch").value.trim() || $("actFailed").checked ? " like that" : " yet"}.</p>`; return; }
  $("actBody").innerHTML = `<div class="table-wrap"><table class="small">
    <thead><tr><th>When</th><th>Who</th><th>Change</th><th>About</th><th>Answer</th></tr></thead>
    <tbody>${rows.map((a) => `<tr>
      <td title="${escapeHtml(dateTime.format(new Date(a.at)))}">${escapeHtml(ago(a.at))}</td>
      <td>${escapeHtml(a.user || "–")}<span class="sub">${escapeHtml(a.client)}</span></td>
      <td>${escapeHtml(a.action)}<span class="sub"><code>${escapeHtml(a.method)} ${escapeHtml(a.pattern)}</code></span></td>
      <td>${!a.subject ? "–" : /^ORD-/.test(a.subject) ? `<button type="button" class="link" data-act-order="${escapeHtml(a.subject)}">${escapeHtml(a.subject)}</button>` : `<code>${escapeHtml(a.subject)}</code>`}</td>
      <td><span class="badge ${a.status >= 400 ? "bad" : "ok"}">${a.status}</span><span class="sub">${count.format(a.millis)} ms</span></td></tr>`).join("")}</tbody></table></div>`;
}

function loadBlocklist() {
  api("/fraud/blocklist").then(renderBlocklist)
    .catch((e) => { $("blBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderBlocklist(entries) {
  $("blBody").innerHTML = `<div class="table-wrap"><table class="small">
    <thead><tr><th>Address or domain</th><th>Does</th><th>Why</th><th class="num">Orders caught</th><th>Until</th><th></th></tr></thead>
    <tbody>${entries.map((e) => `<tr>
      <td><code>${escapeHtml(e.value)}</code></td>
      <td>${e.action === "BLOCK" ? '<span class="badge bad">block</span>' : '<span class="badge warn">watch</span>'}</td>
      <td>${escapeHtml(e.reason)}${e.addedBy ? `<span class="sub">${escapeHtml(e.addedBy)}, ${escapeHtml(ago(e.createdAt))}</span>` : ""}</td>
      <td class="num">${e.builtIn ? "–" : count.format(e.hits)}${e.lastOrderId ? `<span class="sub"><button type="button" class="link" data-bl-order="${escapeHtml(e.lastOrderId)}">${escapeHtml(e.lastOrderId)}</button></span>` : ""}</td>
      <td>${e.builtIn ? "set in the configuration" : e.expiresAt ? escapeHtml(dateTime.format(new Date(e.expiresAt))) : "removed"}</td>
      <td>${e.builtIn ? "" : `<button type="button" class="link" data-bl-remove="${escapeHtml(e.entryId)}">Remove</button>`}</td></tr>`).join("")}</tbody></table></div>`;
}

function addBlocklistEntry(event) {
  event.preventDefault();
  const value = $("blValue").value.trim(), reason = $("blReason").value.trim();
  if (!value) { $("blValue").focus(); return; }
  if (!reason) { $("blReason").focus(); return; }
  const days = $("blDays").value;
  api("/fraud/blocklist", { method: "POST", body: { value, action: $("blAction").value, reason, days: days ? Number(days) : null } })
    .then((e) => { $("blValue").value = ""; $("blReason").value = ""; toast(`${e.value} is on the blocklist`); loadBlocklist(); })
    .catch((e) => toast(e.data && e.data.errors ? Object.values(e.data.errors).join("; ") : e.message, true));
}

function blocklistClick(e) {
  const remove = e.target.closest("[data-bl-remove]");
  if (remove) {
    if (!confirm("Remove this entry? New orders are no longer checked against it.")) return;
    remove.disabled = true;
    api(`/fraud/blocklist/${encodeURIComponent(remove.dataset.blRemove)}`, { method: "DELETE" })
      .then(loadBlocklist).catch((err) => { remove.disabled = false; toast(err.message, true); });
  }
  const order = e.target.closest("[data-bl-order]");
  if (order) { showView("orders"); select(order.dataset.blOrder); }
}

// ---------- Ops: alerts ----------

function loadAlerts() {
  // Not while somebody types a limit: drawing the table again would throw the number away
  if (document.activeElement && document.activeElement.closest("#alertsBody .alert-rules")) return;
  api("/ops/alerts").then(renderAlerts)
    .catch((e) => { $("alertsBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function loadAlertCount() {
  api("/ops/alerts/unseen").then((r) => showAlertCount(r.count)).catch(() => {});
}

function showAlertCount(unseen) {
  $("alertCount").hidden = !unseen;
  $("alertCount").textContent = unseen ? count.format(unseen) : "";
  $("alertCount").title = unseen ? `${unseen} new alert${unseen === 1 ? "" : "s"}` : "";
}

function renderAlerts(o) {
  const n = (v) => count.format(v);
  showAlertCount(o.active.filter((a) => !a.seenAt).length);
  const open = $("alertsBody").querySelector("details[open]") != null;
  const rulesOpen = $("alertsBody").querySelector(".alert-rules[open]") != null;
  const value = (a, v) => (a.rule === "CAMUNDA_UNREACHABLE" ? "" : `${n(v)} ${escapeHtml(a.unit)}, limit ${n(a.limit)}`);
  $("alertsBody").innerHTML = `
    ${o.active.length ? `<ul class="alert-list">${o.active.map((a) => `
      <li class="${a.seenAt ? "seen" : ""}"><div><strong>${escapeHtml(a.label)}</strong> <span>${value(a, a.value)}</span>
        <span class="sub">since ${escapeHtml(ago(a.raisedAt))}${a.peak > a.value ? `, was up to ${n(a.peak)}` : ""}${a.seenAt ? ` · seen by ${escapeHtml(a.seenBy)}` : ""}</span></div>
        ${a.seenAt ? "" : `<button type="button" data-alert-seen="${escapeHtml(a.alertId)}">Mark as seen</button>`}</li>`).join("")}</ul>`
    : `<p class="small"><span class="badge ok">All quiet</span> No value is above its limit.</p>`}
    <details class="tp-table alert-rules"${rulesOpen ? " open" : ""}><summary>Limits</summary>
      <div class="table-wrap"><table>
        <thead><tr><th>Alert when</th><th class="num">Now</th><th>Above</th><th>On</th><th></th></tr></thead>
        <tbody>${o.rules.map((r) => `
          <tr data-alert-rule="${r.rule}"><td>${escapeHtml(r.label)}${r.problem ? `<span class="sub bad-text">could not be read: ${escapeHtml(r.problem)}</span>` : r.changedBy ? `<span class="sub">changed by ${escapeHtml(r.changedBy)} ${escapeHtml(ago(r.changedAt))}</span>` : ""}</td>
            <td class="num">${r.rule === "CAMUNDA_UNREACHABLE" ? (r.value == null ? "–" : r.value ? "no answer" : "answers") : r.value == null ? "–" : n(r.value)}</td>
            <td>${r.rule === "CAMUNDA_UNREACHABLE" ? "" : `<input type="number" min="0" max="1000000" step="1" value="${r.limit}" aria-label="Limit for: ${escapeHtml(r.label)}">`}</td>
            <td><input type="checkbox" ${r.enabled ? "checked" : ""} aria-label="On: ${escapeHtml(r.label)}"></td>
            <td><button type="button" data-alert-save>Save</button></td></tr>`).join("")}</tbody></table></div></details>
    <details class="tp-table alert-past"${open && !rulesOpen ? " open" : ""}><summary>Earlier alerts (${n(o.ended.length)})</summary>
      ${o.ended.length ? `<ul class="stock-lines">${o.ended.map((a) => `<li><strong>${escapeHtml(a.label)}</strong>${a.rule === "CAMUNDA_UNREACHABLE" ? "" : `: up to ${n(a.peak)} ${escapeHtml(a.unit)}, limit ${n(a.limit)}`}
        <span class="sub">${escapeHtml(dateTime.format(new Date(a.raisedAt)))}, for ${duration(new Date(a.endedAt) - new Date(a.raisedAt))}. ${escapeHtml(a.endedBecause)}.</span></li>`).join("")}</ul>` : `<p class="muted small">None yet.</p>`}</details>`;
}

function alertClick(e) {
  const seen = e.target.closest("[data-alert-seen]");
  const save = e.target.closest("[data-alert-save]");
  if (seen) {
    seen.disabled = true;
    api(`/ops/alerts/${encodeURIComponent(seen.dataset.alertSeen)}/seen`, { method: "POST" })
      .then(() => api("/ops/alerts")).then(renderAlerts).catch((err) => { seen.disabled = false; toast(err.message, true); });
  } else if (save) {
    const row = save.closest("tr");
    const limit = row.querySelector("input[type=number]");
    if (limit && (!limit.checkValidity() || limit.value === "")) { limit.reportValidity(); return; }
    save.disabled = true;
    api(`/ops/alerts/rules/${row.dataset.alertRule}`, { method: "PUT", body: { limit: limit ? Number(limit.value) : 0, enabled: row.querySelector("input[type=checkbox]").checked } })
      .then((o) => { renderAlerts(o); toast("Limit saved."); }).catch((err) => { save.disabled = false; toast(err.message, true); });
  }
}

// ---------- Tasks: approvals report ----------

// ---------- Tasks: wait times ----------

function loadTaskTimes() {
  const days = $("ttDays").value;
  api(`/ops/task-times?days=${days}`).then((r) => { if ($("ttDays").value === days) renderTaskTimes(r); })
    .catch((e) => { $("ttBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderTaskTimes(r) {
  const n = (v) => count.format(v);
  const secs = (s) => (s == null ? "–" : s < 1 ? "under 1 s" : duration(s * 1000));
  if (!r.kinds.length) { $("ttBody").innerHTML = `<p class="muted small">No user tasks in this time.</p>`; return; }
  $("ttBody").innerHTML = `${r.sampled ? `<p class="small warn-text">Only the latest ${n(2000)} tasks are counted.</p>` : ""}
    <div class="table-wrap"><table class="small">
      <thead><tr><th>Task</th><th class="num">Finished</th><th class="num" title="Half of the finished tasks took this long or less">Typical</th><th class="num" title="Nine in ten took this long or less">9 in 10 within</th><th class="num" title="Finished after their due date">Late</th><th class="num">Open now</th><th class="num">Waiting longest</th></tr></thead>
      <tbody>${r.kinds.map((k) => `<tr>
        <td>${escapeHtml(k.name)}<span class="sub">${escapeHtml(k.processId)}</span></td>
        <td class="num">${n(k.completed)}</td><td class="num">${secs(k.typicalSeconds)}</td><td class="num">${secs(k.slowSeconds)}</td>
        <td class="num">${k.lateCompleted ? `<span class="badge warn">${n(k.lateCompleted)}</span>` : "0"}</td>
        <td class="num">${n(k.open)}${k.open ? `<span class="sub">${n(k.unassigned)} nobody's${k.overdue ? `, <span class="bad-text">${n(k.overdue)} overdue</span>` : ""}</span>` : ""}</td>
        <td class="num">${secs(k.oldestOpenSeconds)}</td></tr>`).join("")}</tbody></table></div>
    ${r.people.length ? `<div class="table-wrap"><table class="small">
      <thead><tr><th>Person</th><th class="num">Finished</th><th class="num">Typical</th><th class="num">Has open</th><th class="num">Of those overdue</th></tr></thead>
      <tbody>${r.people.map((p) => `<tr><td>${escapeHtml(p.assignee)}</td><td class="num">${n(p.completed)}</td><td class="num">${secs(p.typicalSeconds)}</td>
        <td class="num">${n(p.open)}</td><td class="num">${p.overdue ? `<span class="badge bad">${n(p.overdue)}</span>` : "0"}</td></tr>`).join("")}</tbody></table></div>` : ""}`;
}

function loadApprovals() {
  const days = $("apDays").value;
  api(`/ops/approvals?days=${days}`).then((r) => { if ($("apDays").value === days) renderApprovals(r); })
    .catch((e) => { $("apBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderApprovals(r) {
  const n = (v) => count.format(v);
  const now = `<strong>${n(r.open)}</strong> waiting now${r.overdue ? `, <span class="bad-text">${n(r.overdue)} past the due date</span>` : ""}`;
  if (!r.decided) { $("apBody").innerHTML = `<p class="small">Nothing decided in this time. ${now}.</p>`; return; }
  const share = (part) => `${n(Math.round((part / r.decided) * 100))}%`;
  const decisions = (list) => `<div class="table-wrap"><table>
    <thead><tr><th>Order</th><th>Decision</th><th>By</th><th class="num">Amount</th><th class="num">Took</th><th>Decided</th></tr></thead>
    <tbody>${list.map((d) => `
      <tr><td>${d.orderId ? `<button type="button" class="link" data-ap-order="${escapeHtml(d.orderId)}">${escapeHtml(d.orderId)}</button>` : escapeHtml(d.processInstanceKey)}${d.round > 1 ? ` <span class="muted">round ${n(d.round)}</span>` : ""}</td>
        <td>${d.approved == null ? `<span class="muted">unknown</span>` : d.approved ? `<span class="badge ok">Approved</span>` : `<span class="badge bad">Rejected</span>`}</td>
        <td>${d.approver ? escapeHtml(d.approver) : `<span class="muted">no name given</span>`}</td>
        <td class="num">${d.amount == null ? "–" : eur.format(d.amount)}</td>
        <td class="num">${duration(d.tookMs)}${d.late ? `<span class="sub">${d.handedOver ? "late, handed over" : "late"}</span>` : ""}</td>
        <td>${escapeHtml(ago(d.decidedAt))}</td></tr>`).join("")}</tbody></table></div>`;
  $("apBody").innerHTML = `
    <p class="small"><strong>${n(r.decided)}</strong> decisions: ${n(r.approved)} approved (${share(r.approved)}), ${n(r.rejected)} rejected (${share(r.rejected)}). Half were made within <strong>${duration(r.medianMs)}</strong>, nine in ten within ${duration(r.p90Ms)}; ${n(r.late)} came after the due date and ${n(r.handedOver)} after the hand-over to the managers. ${n(r.fourEyes)} order${r.fourEyes === 1 ? "" : "s"} had a second approver. ${n(r.withdrawn)} task${r.withdrawn === 1 ? "" : "s"} ended without a decision. ${now}.</p>
    ${r.more ? `<p class="muted small">Only the latest ${n(r.decided)} decisions were read.</p>` : ""}
    <div class="table-wrap"><table>
      <thead><tr><th>Approver</th><th class="num">Decided</th><th class="num">Approved</th><th class="num">Rejected</th><th class="num">Late</th><th class="num">Typical time</th><th class="num">Value approved</th></tr></thead>
      <tbody>${r.approvers.map((a) => `
        <tr><td>${a.approver ? escapeHtml(a.approver) : `<span class="muted">no name given</span>`}</td><td class="num">${n(a.decided)}</td><td class="num">${n(a.approved)}</td>
          <td class="num">${n(a.rejected)}</td><td class="num">${n(a.late)}</td><td class="num">${duration(a.medianMs)}</td><td class="num">${eur.format(a.approvedAmount)}</td></tr>`).join("")}</tbody></table></div>
    <details class="tp-table"><summary>Took longest</summary>${decisions(r.slowest)}</details>
    <details class="tp-table"><summary>Latest decisions</summary>${decisions(r.latest)}</details>`;
}

// ---------- Heatmap: handbook ----------

function loadHandbook() {
  const id = state.hmProcess;
  $("hbFile").href = `/ops/handbook/${id}.md`;
  if (!$("hbBox").open || $("hbBody").dataset.process === id) return;
  $("hbBody").innerHTML = `<p class="muted small">Loading…</p>`;
  delete $("hbBody").dataset.process;
  api(`/ops/handbook/${id}`).then((g) => {
    if (id !== state.hmProcess) return;
    $("hbBody").dataset.process = id;
    $("hbBody").innerHTML = `<p class="small"><strong>${escapeHtml(g.name)}</strong> <span class="muted">version ${count.format(g.version)}</span></p>
      ${g.documentation ? `<p class="small">${codeText(g.documentation)}</p>` : ""}${handbookSteps(g.steps)}`;
  }).catch((e) => { if (id === state.hmProcess) $("hbBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

// `text` in backticks as code; everything else stays text
function codeText(text) {
  return text.split("`").map((t, i) => (i % 2 ? `<code>${escapeHtml(t)}</code>` : escapeHtml(t))).join("");
}

function handbookSteps(steps) {
  const points = (list) => list.map((t) => `<li>${codeText(t)}</li>`).join("");
  return `<ol>${steps.map((s) => `
    <li><strong>${escapeHtml(s.name)}</strong> <span class="hb-kind">${escapeHtml(s.kind)}</span>
      ${s.text ? `<div>${codeText(s.text)}</div>` : ""}
      ${s.documentation ? `<div class="hb-doc">${escapeHtml(s.documentation)}</div>` : ""}
      ${s.ways.length || s.events.length ? `<ul>${points(s.ways)}${points(s.events)}</ul>` : ""}
      ${s.steps.length ? handbookSteps(s.steps) : ""}</li>`).join("")}</ol>`;
}

// ---------- Ops: deployed resources ----------

const RES_TYPE = { PROCESS: "Process", DECISION: "Decisions", FORM: "Form" };
const RES_MATCH = {
  SAME: ["ok", "this app's file", "The newest version is the file this app ships"],
  OLDER: ["warn", "changed after", "The app's file is an older version: something else was deployed on top of it"],
  DIFFERENT: ["warn", "different", "None of the latest versions is the file this app ships"],
  NOT_IN_APP: ["", "not from this app", "The app ships no file with this id"],
  UNKNOWN: ["", "can't tell", "Camunda offers no way to read it: no recent user task has shown this form"],
};

function loadResources() {
  api("/ops/resources").then(renderResources)
    .catch((e) => { $("resBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderResources(o) {
  const picked = {}; // a refresh keeps the versions picked
  $("resBody").querySelectorAll("select[data-res-of]").forEach((s) => { if (s.selectedIndex > 0) picked[s.dataset.resOf] = s.value; });
  $("resBody").innerHTML = `
    <div class="table-wrap"><table class="res-table">
      <thead><tr><th>Resource</th><th>Uses / used by</th><th>Newest version</th><th>Version</th><th></th></tr></thead>
      <tbody>${o.resources.map((r) => {
        const of = `${r.type}:${r.id}`;
        const [tone, label, title] = RES_MATCH[r.match];
        const uses = r.uses.map((u) => u.id).join(", ");
        return `<tr>
          <td>${escapeHtml(r.name)}<span class="sub">${RES_TYPE[r.type]} · ${escapeHtml(r.id)}${r.decisions.length ? ` (${escapeHtml(r.decisions.join(", "))})` : ""}</span></td>
          <td class="small">${uses ? `uses ${escapeHtml(uses)}` : ""}${uses && r.usedBy.length ? "<br>" : ""}${r.usedBy.length ? `used by ${escapeHtml(r.usedBy.join(", "))}` : ""}${!uses && !r.usedBy.length ? "–" : ""}</td>
          <td><span class="badge ${tone}" title="${escapeHtml(title)}">${label}</span><span class="sub">${r.match === "OLDER" ? `this app's is v${r.appVersion}` : escapeHtml(r.appFile || "")}</span></td>
          <td>${r.versions.length === 0 ? `<span class="muted small">not used yet</span>` : `<select data-res-of="${escapeHtml(of)}" aria-label="Version of ${escapeHtml(r.name)}">${r.versions.map((v) =>
            `<option value="${escapeHtml(v.key)}" ${picked[of] === String(v.key) ? "selected" : ""}>v${escapeHtml(v.version)}${v.versionTag ? ` (${escapeHtml(v.versionTag)})` : ""}${v.fileName && v.fileName !== r.appFile ? ` · ${escapeHtml(v.fileName)}` : ""}${v.state === "ACTIVE" ? "" : ` · ${escapeHtml(v.state.toLowerCase())}`}</option>`).join("")}</select>`}</td>
          <td>${r.versions.length === 0 ? "" : `<div class="row-actions"><button type="button" data-res="view">View</button><button type="button" data-res="download">Download</button></div>`}</td>
        </tr>`;
      }).join("")}</tbody></table></div>
    ${o.more ? `<p class="muted small">There are more versions in Camunda than are listed; the oldest are left out.</p>` : ""}`;
}

/** Shows or saves the version picked in the button's row. The server always sends it as a download. */
async function fetchResource(button) {
  const select = button.closest("tr").querySelector("select");
  const type = select.dataset.resOf.slice(0, select.dataset.resOf.indexOf(":"));
  const url = new URL(`/ops/resources/${type}/${encodeURIComponent(select.value)}`, location.origin);
  if (button.dataset.res === "download") {
    const link = document.createElement("a");
    link.href = url.href;
    link.download = "";
    document.body.append(link);
    link.click();
    link.remove();
    return;
  }
  button.disabled = true;
  try {
    const response = await fetch(url);
    if (!response.ok) throw new Error(`Camunda could not return the file (HTTP ${response.status})`);
    const name = (/filename="([^"]+)"/.exec(response.headers.get("Content-Disposition") || "") || [])[1] || "";
    const text = await response.text();
    $("resFile").innerHTML = `
      <div class="row-actions"><strong>${escapeHtml(name)}</strong><button type="button" class="icon" aria-label="Close">×</button></div>
      <pre tabindex="0">${escapeHtml(text)}</pre>`;
    $("resFile").querySelector("button").addEventListener("click", () => { $("resFile").hidden = true; });
    $("resFile").hidden = false;
    $("resFile").scrollIntoView({ block: "nearest" });
  } catch (e) {
    toast(e.message, true);
  } finally {
    button.disabled = false;
  }
}

// ---------- Order details: move to another step (process instance modification) ----------

const MOVE_SCOPE_TYPES = ["SUB_PROCESS", "EVENT_SUB_PROCESS", "MULTI_INSTANCE_BODY", "AD_HOC_SUB_PROCESS"];

function loadMove(instanceKey) {
  const id = state.selectedId;
  if (!id || !$("dMove").open) return;
  const q = instanceKey ? `?instance=${encodeURIComponent(instanceKey)}` : "";
  api(`/orders/${encodeURIComponent(id)}/modify${q}`)
    .then((o) => { if (state.selectedId === id) renderMove(o); })
    .catch((e) => { $("dMoveBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderMove(o) {
  if (!o.available) {
    $("dMoveBody").innerHTML = `<p class="small muted">${escapeHtml(o.message)}</p>`;
    return;
  }
  const groups = {};
  o.targets.forEach((t) => { (groups[t.inside || ""] = groups[t.inside || ""] || []).push(t); });
  const targetOptions = Object.entries(groups).map(([inside, ts]) => `
    <optgroup label="${escapeHtml(inside ? `inside ${inside}` : o.processId)}">${ts.map((t) =>
      `<option value="${escapeHtml(t.elementId)}">${escapeHtml(t.name || t.elementId)} (${escapeHtml(typeLabel(t.type))})</option>`).join("")}</optgroup>`).join("");
  $("dMoveBody").innerHTML = `
    <form id="moveForm" class="move-form" novalidate>
      ${o.instances.length > 1 ? `<label class="inline-label">Instance <select id="moveInstance">${o.instances.map((i) =>
        `<option value="${escapeHtml(i.processInstanceKey)}"${i.processInstanceKey === o.processInstanceKey ? " selected" : ""}>${escapeHtml(i.processId)} v${i.version}${i.root ? " (the order)" : " (called by the order)"}</option>`).join("")}</select></label>` : `<p class="small">${escapeHtml(o.processId)} v${o.version}</p>`}
      <h4 class="small">End these steps</h4>
      <ul class="changes-list small">${o.active.map((a) => `<li><label><input type="checkbox" value="${escapeHtml(a.elementInstanceKey)}"${MOVE_SCOPE_TYPES.includes(a.type) ? "" : " checked"}>
        ${escapeHtml(a.name || a.elementId)} <span class="muted">${escapeHtml(typeLabel(a.type.toLowerCase().replace(/_(.)/g, (m, c) => c.toUpperCase())))} · <code>${escapeHtml(a.elementId)}</code></span></label></li>`).join("") || '<li class="muted">Nothing is active.</li>'}</ul>
      <label class="small">Start this step <select id="moveTarget">${targetOptions}</select></label>
      <label class="small">Variables to set (JSON object, optional)
        <textarea id="moveVars" rows="2" placeholder='{"approved": true}'></textarea>
      </label>
      <div class="row-actions"><button type="submit" class="primary" id="moveSubmit">Move</button></div>
      <p class="small" id="moveResult" aria-live="polite"></p>
    </form>`;
  if ($("moveInstance")) $("moveInstance").addEventListener("change", (e) => loadMove(e.target.value));
  $("moveForm").addEventListener("submit", (e) => { e.preventDefault(); submitMove(o); });
}

function submitMove(o) {
  const orderId = state.selectedId;
  const terminate = [...$("moveForm").querySelectorAll('input[type="checkbox"]:checked')].map((c) => c.value);
  const target = o.targets.find((t) => t.elementId === $("moveTarget").value);
  const ending = o.active.filter((a) => terminate.includes(String(a.elementInstanceKey))).map((a) => a.name || a.elementId);
  const text = ending.length ? `End ${ending.join(", ")} and start "${target.name || target.elementId}"` : `Start "${target.name || target.elementId}" while the other steps go on`;
  if (!confirm(`${text} in ${o.processId} of ${orderId}?`)) return;
  $("moveSubmit").disabled = true;
  api(`/orders/${encodeURIComponent(orderId)}/modify`, { method: "POST", body: {
    instanceKey: o.processInstanceKey, activate: target.elementId, terminate, variables: $("moveVars").value.trim() || null } })
    .then((r) => {
      toast(r.message);
      $("moveResult").innerHTML = `<span class="ok-text">${escapeHtml(r.message)}</span>`;
      // Camunda's search data follows a moment later
      setTimeout(() => {
        if (state.selectedId !== orderId) return;
        api(`/orders/${encodeURIComponent(orderId)}`).then((d) => { if (state.selectedId === orderId) { state.detail = d; renderDetail(); } });
        loadRepair(orderId);
        loadMove(o.processInstanceKey);
      }, 2000);
    })
    .catch((e) => { $("moveResult").innerHTML = `<span class="bad-text">${escapeHtml(e.message)}</span>`; })
    .finally(() => { if ($("moveSubmit")) $("moveSubmit").disabled = false; });
}

// ---------- Timers ----------

const TIMER_STATUS = { WAITING: ["info", "waiting"], LATE: ["bad", "late"], FIRED: ["ok", "fired"], DONE: ["ok", "all fired"], UNKNOWN: ["warn", "can't tell"] };
const TIMER_TYPE = { timeDuration: "after", timeDate: "at", timeCycle: "every" };

function timerKind(t) {
  if (t.kind === "START") return "starts an instance";
  if (t.kind === "CATCH") return "timer event";
  return `${t.interrupting ? "interrupting" : "non-interrupting"} on ${escapeHtml(t.waitsOnName || "")}`;
}

function dueText(t) {
  if (!t.dueAt) return t.note ? `<span class="muted">${escapeHtml(t.note)}</span>` : '<span class="muted">—</span>';
  const ms = new Date(t.dueAt) - Date.now();
  return `<span title="${escapeHtml(dateTime.format(new Date(t.dueAt)))}">${ms >= 0 ? `in ${escapeHtml(duration(ms))}` : `${escapeHtml(duration(-ms))} ago`}</span>`;
}

function timerSubject(t) {
  if (!t.subjectId) return t.kind === "START" ? '<span class="muted">next instance</span>' : `<code>${escapeHtml(t.processInstanceKey)}</code>`;
  return t.subjectType === "ORDER" ? `<button type="button" class="link order-id" data-timer-order="${escapeHtml(t.subjectId)}">${escapeHtml(t.subjectId)}</button>` : escapeHtml(t.subjectId);
}

function loadTimers() {
  return api("/ops/timers").then(renderTimers)
    .catch((e) => { $("timerBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderTimers(o) {
  const statuses = (by) => Object.entries(by).map(([s, n]) => `<span class="badge ${TIMER_STATUS[s][0]}">${count.format(n)} ${TIMER_STATUS[s][1]}</span>`).join(" ");
  $("timerBody").innerHTML = `
    <div class="ct-tiles">
      <div class="ct-tile"><span class="muted small">Timers in running instances</span><strong>${count.format(o.total)}</strong></div>
      <div class="ct-tile"><span class="muted small">Fire within an hour</span><strong>${count.format(o.dueWithinHour)}</strong></div>
      <div class="ct-tile"><span class="muted small">Late</span><strong class="${o.late ? "bad-text" : ""}">${count.format(o.late)}</strong><span class="muted small">due over 30 s ago, still waiting</span></div>
    </div>
    ${o.truncated ? '<p class="small warn-text">More than 1,000 instances wait at one element: only the first 1,000 are counted.</p>' : ""}
    <div class="table-wrap"><table class="small"><thead><tr><th>Timer</th><th>Fires</th><th class="num">Instances</th><th>Now</th><th>Next</th></tr></thead><tbody>
      ${o.groups.map((g) => `<tr>
        <td><strong>${escapeHtml(g.name || g.elementId)}</strong> <span class="muted">${escapeHtml(g.processId)}</span><div class="muted">${timerKind(g)}</div></td>
        <td>${escapeHtml(TIMER_TYPE[g.type] || g.type)} <code>${escapeHtml(g.expression || "")}</code></td>
        <td class="num">${count.format(g.count)}</td>
        <td>${statuses(g.byStatus)}</td>
        <td>${g.nextDueAt ? dueText({ dueAt: g.nextDueAt }) : '<span class="muted">—</span>'}</td>
      </tr>`).join("") || '<tr><td colspan="5" class="muted">No timer is waiting.</td></tr>'}
    </tbody></table></div>
    ${o.next.length ? `<h4 class="small">Next to fire</h4>
    <ul class="stock-lines timer-next">${o.next.slice(0, 12).map((t) => `<li class="outbox-item"><span class="badge ${TIMER_STATUS[t.status][0]}">${escapeHtml(TIMER_STATUS[t.status][1])}</span> ${dueText(t)} · ${timerSubject(t)} <span class="small">${escapeHtml(t.name || t.elementId)}</span> <span class="muted small">${escapeHtml(t.processId)} · ${escapeHtml(t.value || t.expression || "")}</span></li>`).join("")}</ul>` : ""}`;
  $("timerBody").querySelectorAll("[data-timer-order]").forEach((b) => b.addEventListener("click", () => { showView("orders"); select(b.dataset.timerOrder); }));
}

function loadOrderTimers() {
  const id = state.selectedId;
  if (!id || !$("dTimers").open) return;
  api(`/orders/${encodeURIComponent(id)}/timers`)
    .then((list) => {
      if (state.selectedId !== id) return;
      $("dTimersBody").innerHTML = list.length ? `<ul class="stock-lines">${list.map((t) => `
        <li class="outbox-item"><span class="badge ${TIMER_STATUS[t.status][0]}">${escapeHtml(TIMER_STATUS[t.status][1])}</span>
          <strong class="small">${escapeHtml(t.name || t.elementId)}</strong>
          <span class="muted small">${escapeHtml(t.processId)}, ${timerKind(t)}, ${escapeHtml(TIMER_TYPE[t.type] || t.type)} ${escapeHtml(t.value || t.expression || "")}${t.fired != null ? ` · fired ${t.fired} of ${t.repetitions ?? "∞"}` : ""}</span>
          <span class="small">${t.status === "FIRED" || t.status === "DONE" ? escapeHtml(t.note || "") : dueText(t)}</span></li>`).join("")}</ul>`
        : '<p class="muted small">No timer is waiting in this order\'s instances.</p>';
    })
    .catch((e) => { $("dTimersBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

// ---------- Ops: waiting longer than usual ----------

function stepTypeLabel(type) {
  return typeLabel(String(type || "").toLowerCase().replace(/_(.)/g, (m, c) => c.toUpperCase()));
}

function loadSlowSteps() {
  return api(`/ops/slow-steps?factor=${encodeURIComponent($("slowFactor").value)}`).then(renderSlowSteps)
    .catch((e) => { $("slowBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderSlowSteps(o) {
  const subject = (w) => !w.subjectId ? `<code>${escapeHtml(w.processInstanceKey)}</code>`
    : w.subjectType === "ORDER" && !w.inApp ? `${escapeHtml(w.subjectId)} <span class="muted">(not in this app's database)</span>`
    : w.subjectType === "ORDER" ? `<button type="button" class="link order-id" data-slow-order="${escapeHtml(w.subjectId)}">${escapeHtml(w.subjectId)}</button>`
    : escapeHtml(w.subjectId);
  const groups = o.groups.filter((g) => g.slow > 0 || g.thresholdMs == null);
  $("slowBody").innerHTML = `
    <div class="ct-tiles">
      <div class="ct-tile"><span class="muted small">Instances in a step now</span><strong>${count.format(o.active)}</strong></div>
      <div class="ct-tile"><span class="muted small">Waiting longer than usual</span><strong class="${o.slow ? "warn-text" : ""}">${count.format(o.slow)}</strong><span class="muted small">over ${o.factor} × the step's usual time</span></div>
      <div class="ct-tile"><span class="muted small">No baseline</span><strong>${count.format(o.withoutBaseline)}</strong><span class="muted small">the step rarely completed</span></div>
    </div>
    ${o.truncated ? '<p class="small warn-text">More than 10,000 instances are in steps of one type: only the first 10,000 are looked at.</p>' : ""}
    <div class="table-wrap"><table class="small"><thead><tr><th>Step</th><th class="num">In it now</th><th class="num">Longer than usual</th><th>Usually (median · 90%)</th><th>Counts after</th><th>Waiting since</th></tr></thead><tbody>
      ${groups.map((g) => `<tr>
        <td><strong>${escapeHtml(g.name || g.elementId)}</strong> <span class="muted">${escapeHtml(g.processId)} · ${escapeHtml(stepTypeLabel(g.type))}</span>${g.incidents ? ` <span class="badge bad">${count.format(g.incidents)} incident${g.incidents === 1 ? "" : "s"}</span>` : ""}</td>
        <td class="num">${count.format(g.active)}</td>
        <td class="num">${g.thresholdMs == null ? '<span class="muted">—</span>' : `<strong class="warn-text">${count.format(g.slow)}</strong>`}</td>
        <td>${g.p90Ms == null ? `<span class="muted">no baseline (${count.format(g.measured)} run${g.measured === 1 ? "" : "s"})</span>` : `${duration(g.p50Ms)} · ${duration(g.p90Ms)} <span class="muted">(${count.format(g.measured)} runs)</span>`}</td>
        <td>${g.thresholdMs == null ? '<span class="muted">—</span>' : duration(g.thresholdMs)}</td>
        <td><span title="${escapeHtml(dateTime.format(new Date(g.oldestSince)))}">${ago(g.oldestSince)}</span></td>
      </tr>`).join("") || `<tr><td colspan="6" class="muted">No instance is waiting longer than usual.</td></tr>`}
    </tbody></table></div>
    ${o.groups.length > groups.length ? `<p class="muted small">${count.format(o.groups.length - groups.length)} more step${o.groups.length - groups.length === 1 ? "" : "s"} with instances in them, all within the usual time.</p>` : ""}
    ${o.waiting.length ? `<h4 class="small">Longest waits${o.slow > o.waiting.length ? ` (the ${o.waiting.length} furthest over)` : ""}</h4>
    <ul class="stock-lines slow-list">${o.waiting.map((w) => `<li class="outbox-item">
      <span class="badge warn">${w.times >= 1000 ? "1,000+" : count.format(w.times)} ×</span> ${subject(w)}
      <span class="small">${escapeHtml(w.name || w.elementId)}</span>
      <span class="muted small">${escapeHtml(w.processId)} · waiting ${duration(w.ageMs)}, usually ${duration(w.p90Ms)}</span>
      ${w.incident ? '<span class="badge bad">incident</span>' : ""}</li>`).join("")}</ul>` : ""}`;
  $("slowBody").querySelectorAll("[data-slow-order]").forEach((b) => b.addEventListener("click", () => { showView("orders"); select(b.dataset.slowOrder); }));
}

// ---------- Ops: incidents by cause ----------

const INCIDENT_TYPE = {
  JOB_NO_RETRIES: { label: "Job out of retries", hint: "The worker failed until no retries were left. Fix what it reports, then retry: the job gets its retries back and the worker tries again." },
  UNHANDLED_ERROR_EVENT: { label: "Uncaught BPMN error", hint: "A worker threw a BPMN error that no boundary or event sub-process catches. Catch it in the model, or move the instance on (Move to another step)." },
  IO_MAPPING_ERROR: { label: "Input/output mapping failed", hint: "A mapping refers to a variable that is missing or of the wrong type. Set the variable (Process variables), then retry." },
  EXTRACT_VALUE_ERROR: { label: "Expression failed", hint: "An expression (a gateway condition, a correlation key, a timer) could not be evaluated. Set the variable it needs, then retry." },
  CONDITION_ERROR: { label: "No gateway condition matched", hint: "None of the outgoing flows' conditions was true and there is no default flow. Change the variables, then retry." },
  CALLED_ELEMENT_ERROR: { label: "Called process missing", hint: "The process a call activity starts is not deployed. Deploy it, then retry." },
  DECISION_EVALUATION_ERROR: { label: "Decision failed", hint: "The DMN decision could not be evaluated with these inputs. Check the inputs or the table, then retry." },
  CALLED_DECISION_ERROR: { label: "Called decision missing", hint: "The decision a business rule task evaluates is not deployed. Deploy it, then retry." },
  MESSAGE_SIZE_EXCEEDED: { label: "Variables too large", hint: "The job's variables are too big to hand to a worker. Make them smaller, then retry." },
  FORM_NOT_FOUND: { label: "Form missing", hint: "The user task's form is not deployed. Deploy it, then retry." },
  RESOURCE_NOT_FOUND: { label: "Resource missing", hint: "A deployed resource the step needs is missing. Deploy it, then retry." },
  EXECUTION_LISTENER_NO_RETRIES: { label: "Execution listener out of retries", hint: "An execution listener's worker failed until no retries were left. Fix it, then retry." },
  TASK_LISTENER_NO_RETRIES: { label: "Task listener out of retries", hint: "A task listener's worker failed until no retries were left. Fix it, then retry." },
};

function incidentType(t) {
  return INCIDENT_TYPE[t] || { label: String(t || "Unknown").toLowerCase().replace(/_/g, " "), hint: "" };
}

function loadIncidents() {
  return api("/ops/incidents").then(renderIncidents)
    .catch((e) => { $("incBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function incidentSubject(s) {
  const since = s.created ? ` <span class="muted">${escapeHtml(ago(s.created))}</span>` : "";
  if (!s.id) return `<li><code>${escapeHtml(s.processInstanceKey)}</code>${since}</li>`;
  if (s.type === "ORDER" && !s.inApp) return `<li>${escapeHtml(s.id)} <span class="muted">(not in this app's database)</span>${since}</li>`;
  const id = escapeHtml(s.id);
  const link = s.type === "ORDER" ? `<button type="button" class="link order-id" data-inc-order="${id}">${id}</button>`
    : s.type === "RETURN" ? `<button type="button" class="link order-id" data-inc-return="${id}">${id}</button>`
    : s.type === "CASE" ? `<button type="button" class="link order-id" data-inc-case="${id}">${id}</button>`
    : `${escapeHtml((s.type || "").toLowerCase())} ${id}`;
  return `<li>${link}${since}</li>`;
}

function renderIncidents(o) {
  state.incidents = o;
  const open = state.incOpen || (state.incOpen = new Set());
  if (!o.total) {
    $("incBody").innerHTML = '<p class="small muted">No open incident in any process.</p>';
    return;
  }
  $("incBody").innerHTML = `
    <div class="ct-tiles">
      <div class="ct-tile"><span class="muted small">Open incidents</span><strong class="bad-text">${count.format(o.total)}</strong><span class="muted small">in ${count.format(o.processes)} process${o.processes === 1 ? "" : "es"}</span></div>
      <div class="ct-tile"><span class="muted small">Causes</span><strong>${count.format(o.groups.length)}</strong></div>
      <div class="ct-tile"><span class="muted small">New in the last 24 hours</span><strong class="${o.last24h ? "warn-text" : ""}">${count.format(o.last24h)}</strong></div>
    </div>
    ${o.truncated ? `<p class="small warn-text">More than ${count.format(o.total)} incidents are open: only the first ${count.format(o.total)} are grouped.</p>` : ""}
    <ul class="inc-groups">${o.groups.map((g) => {
      const t = incidentType(g.errorType);
      const showMessage = g.sampleMessage && g.sampleMessage !== g.cause;
      return `<li><details class="inc-group" data-inc-group="${escapeHtml(g.id)}" ${open.has(g.id) ? "open" : ""}>
        <summary>
          <span class="badge bad">${count.format(g.count)}</span>
          <span class="inc-cause">${escapeHtml(g.cause)}</span>
          <span class="muted small">${escapeHtml(g.elementName || g.elementId)} · ${escapeHtml(g.processId)}${g.versions.length ? ` v${g.versions.map(escapeHtml).join(", v")}` : ""} · ${escapeHtml(t.label)}</span>
          <span class="muted small" title="${escapeHtml(dateTime.format(new Date(g.oldest)))} – ${escapeHtml(dateTime.format(new Date(g.newest)))}">since ${escapeHtml(ago(g.oldest))}${g.count > 1 ? `, latest ${escapeHtml(ago(g.newest))}` : ""}</span>
          ${g.last24h ? `<span class="badge warn">${count.format(g.last24h)} new today</span>` : ""}
        </summary>
        <div class="inc-body">
          ${t.hint ? `<p class="small">${escapeHtml(t.hint)}</p>` : ""}
          ${showMessage ? `<div><div class="muted small">The latest message in full (incident <code>${escapeHtml(g.sampleIncidentKey)}</code>${g.sampleJobKey ? `, job <code>${escapeHtml(g.sampleJobKey)}</code>` : ""})</div><pre class="inc-message">${escapeHtml(g.sampleMessage)}</pre></div>` : ""}
          <div>
            <div class="muted small">Instances it stops, the longest first${g.moreSubjects ? ` (the first ${count.format(g.subjects.length)} of ${count.format(g.count)})` : ""}:</div>
            <ul class="inc-subjects">${g.subjects.map(incidentSubject).join("")}</ul>
          </div>
          ${g.retryOrderIds.length ? `<div class="row-actions">
            <button type="button" data-inc-retry="${escapeHtml(g.id)}">Retry the incidents of ${count.format(g.retryOrderIds.length)} order${g.retryOrderIds.length === 1 ? "" : "s"}</button>
            <span class="muted small">${g.ordersInApp > g.retryOrderIds.length ? `${count.format(g.ordersInApp)} orders of this app have it; a batch takes ${count.format(g.retryOrderIds.length)}, so run it again for the rest. ` : ""}Runs as a bulk action: its progress shows under Bulk actions.</span>
          </div>` : ""}
        </div>
      </details></li>`;
    }).join("")}</ul>`;
  const body = $("incBody");
  body.querySelectorAll("[data-inc-group]").forEach((d) => d.addEventListener("toggle", () => {
    if (d.open) open.add(d.dataset.incGroup); else open.delete(d.dataset.incGroup);
  }));
  body.querySelectorAll("[data-inc-order]").forEach((b) => b.addEventListener("click", () => { showView("orders"); select(b.dataset.incOrder); }));
  body.querySelectorAll("[data-inc-return]").forEach((b) => b.addEventListener("click", () => selectReturn(b.dataset.incReturn)));
  body.querySelectorAll("[data-inc-case]").forEach((b) => b.addEventListener("click", () => selectCase(b.dataset.incCase)));
  body.querySelectorAll("[data-inc-retry]").forEach((b) => b.addEventListener("click", () => retryIncidentGroup(b)));
}

function retryIncidentGroup(button) {
  const g = (state.incidents?.groups || []).find((x) => x.id === button.dataset.incRetry);
  if (!g || !g.retryOrderIds.length) return;
  const n = g.retryOrderIds.length;
  if (!confirm(`Retry the incidents of ${n} order${n === 1 ? "" : "s"} failing with "${g.cause}"? Camunda runs it as a batch operation on exactly these orders' instances. A simulated shipping outage is switched off first.`)) return;
  button.disabled = true;
  api("/ops/bulk", { method: "POST", body: { action: "RETRY_INCIDENTS", orderIds: g.retryOrderIds } })
    .then((res) => {
      state.bulkResult = res;
      const started = res.batches.reduce((sum, b) => sum + b.total, 0);
      toast(res.batches.length
        ? `Retry incidents: ${started} instance${started === 1 ? "" : "s"} in a batch operation` + (res.skipped.length ? `, ${res.skipped.length} order${res.skipped.length === 1 ? "" : "s"} skipped` : "")
        : `Nothing to do: ${res.skipped.length} order${res.skipped.length === 1 ? "" : "s"} skipped`, res.batches.length === 0);
      renderBulkResult();
      loadBulk();
      setTimeout(loadIncidents, 11000);
    })
    .catch((e) => { toast(e.message, true); button.disabled = false; });
}

// ---------- Ops: find instances by variable ----------

const STATE_BADGE = { ACTIVE: "info", COMPLETED: "ok", TERMINATED: "warn" };

function fillFindProcesses() {
  const sel = $("findProcess");
  if (sel.options.length > 1 || !state.ops) return;
  state.ops.forEach((p) => sel.insertAdjacentHTML("beforeend", `<option value="${escapeHtml(p.processId)}">${escapeHtml(p.processId)}</option>`));
}

function findInstances(event) {
  event.preventDefault();
  const value = $("findValue").value.trim();
  if (!value) { $("findValue").focus(); return; }
  const params = new URLSearchParams({ value, match: $("findMatch").value, limit: "25" });
  if ($("findName").value.trim()) params.set("name", $("findName").value.trim());
  if ($("findState").value) params.set("state", $("findState").value);
  if ($("findProcess").value) params.set("processId", $("findProcess").value);
  $("findResult").innerHTML = '<p class="muted small">Searching…</p>';
  api(`/ops/find?${params}`).then(renderFind)
    .catch((e) => { $("findResult").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function subjectLink(f) {
  if (!f.subjectId) return '<span class="muted">—</span>';
  const id = escapeHtml(f.subjectId);
  if (f.subjectType === "ORDER") return `<button type="button" class="link order-id" data-find-order="${id}">${id}</button>`;
  if (f.subjectType === "RETURN") return `<button type="button" class="link order-id" data-find-return="${id}">${id}</button>`;
  if (f.subjectType === "CASE") return `<button type="button" class="link order-id" data-find-case="${id}">${id}</button>`;
  return `<span>${escapeHtml((f.subjectType || "").toLowerCase())} ${id}</span>`;
}

function renderFind(r) {
  const what = `${r.name ? `<code>${escapeHtml(r.name)}</code>` : "any variable"} ${r.match === "EXACT" ? "is" : "contains"} <code>${escapeHtml(r.searchedValue)}</code>`;
  if (!r.instances.length) {
    $("findResult").innerHTML = `<p class="small muted">No instance where ${what}${r.variablesMatched ? " (the variables found belong to instances the state or process filter left out)" : ""}.</p>`;
    return;
  }
  $("findResult").innerHTML = `
    <p class="small">${count.format(r.instancesMatched)} instance${r.instancesMatched === 1 ? "" : "s"} where ${what}${r.instancesMatched > r.instances.length ? `, the newest ${r.instances.length} shown` : ""}${r.moreVariables ? ` <span class="warn-text">(${count.format(r.variablesMatched)} variables matched; the first 500 were looked at: narrow the search)</span>` : ""}.</p>
    <div class="table-wrap"><table class="small"><thead><tr><th>Process</th><th>Instance</th><th>State</th><th>Started</th><th>About</th><th>Matching variables</th></tr></thead><tbody>
      ${r.instances.map((f) => `<tr>
        <td>${escapeHtml(f.processId)} <span class="muted">v${f.version}</span>${f.parentProcessInstanceKey ? '<div class="muted">called by another instance</div>' : ""}</td>
        <td><code>${escapeHtml(f.processInstanceKey)}</code></td>
        <td><span class="badge ${STATE_BADGE[f.state] || "info"}">${escapeHtml(f.state.toLowerCase())}</span>${f.incident ? ' <span class="badge bad">incident</span>' : ""}</td>
        <td>${escapeHtml(ago(f.startDate))}</td>
        <td>${subjectLink(f)}</td>
        <td>${f.hits.map((h) => `<div><code>${escapeHtml(h.name)}</code> = <span class="find-value">${escapeHtml(h.value)}</span>${h.local ? ' <span class="muted">(in a sub-scope)</span>' : ""}${h.truncated ? ' <span class="muted">(truncated)</span>' : ""}</div>`).join("")}</td>
      </tr>`).join("")}
    </tbody></table></div>`;
  $("findResult").querySelectorAll("[data-find-order]").forEach((b) => b.addEventListener("click", () => { showView("orders"); select(b.dataset.findOrder); }));
  $("findResult").querySelectorAll("[data-find-return]").forEach((b) => b.addEventListener("click", () => selectReturn(b.dataset.findReturn)));
  $("findResult").querySelectorAll("[data-find-case]").forEach((b) => b.addEventListener("click", () => selectCase(b.dataset.findCase)));
}

// ---------- Ops: cluster ----------

const USAGE_LABEL = { TODAY: "Today", LAST_7_DAYS: "Last 7 days", LAST_30_DAYS: "Last 30 days" };
const ROLE_BADGE = { LEADER: "ok", FOLLOWER: "info", INACTIVE: "warn" };

function loadCluster() {
  return api("/ops/cluster").then(renderCluster)
    .catch((e) => { $("clusterBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

// "PT5M" -> "5 min" (the client settings are ISO-8601 durations)
function isoDuration(d) {
  const m = /^PT(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?$/.exec(d || "");
  if (!m) return escapeHtml(d);
  const ms = ((+m[1] || 0) * 3600 + (+m[2] || 0) * 60 + (+m[3] || 0)) * 1000;
  return `<span title="${escapeHtml(d)}">${escapeHtml(duration(ms))}</span>`;
}

function renderCluster(c) {
  const warnings = c.warnings.map((w) => `<div class="callout ${w.level === "bad" ? "bad" : w.level === "warn" ? "warn" : "info"} small">${escapeHtml(w.text)}</div>`).join("");
  const cl = c.client;
  const clientRows = cl ? `
    <table class="cluster-kv small"><tbody>
      <tr><th>Client</th><td>camunda-client-java ${escapeHtml(cl.version || "?")}</td></tr>
      <tr><th>REST / gRPC</th><td><code>${escapeHtml(cl.restAddress)}</code> · <code>${escapeHtml(cl.grpcAddress)}</code></td></tr>
      <tr><th>Job workers</th><td>${cl.executionThreads} thread(s), up to ${cl.maxJobsActive} jobs at once per worker, job timeout ${isoDuration(cl.jobTimeout)}, poll every ${isoDuration(cl.pollInterval)}${cl.streamEnabled ? ", job streaming on" : ""}</td></tr>
      <tr><th>Requests</th><td>timeout ${isoDuration(cl.requestTimeout)} · messages live ${isoDuration(cl.messageTimeToLive)} by default · tenant ${escapeHtml(cl.defaultTenantId)}</td></tr>
    </tbody></table>` : "";
  if (!c.reachable) {
    $("clusterBody").innerHTML = `${warnings}<p class="small muted">${escapeHtml(c.error || "")}</p>${clientRows}`;
    return;
  }
  const usage = c.usage.map((u) => `
    <tr><td>${escapeHtml(USAGE_LABEL[u.period] || u.period)}</td><td class="num">${count.format(u.processInstances)}</td><td class="num">${count.format(u.decisionInstances)}</td><td class="num">${count.format(u.assignees)}</td></tr>`).join("");
  $("clusterBody").innerHTML = `
    <div class="ct-tiles">
      <div class="ct-tile"><span class="muted small">Status</span><strong class="${c.status === "UP" ? "ok-text" : "bad-text"}">${escapeHtml(c.status)}</strong><span class="muted small">answered in ${count.format(c.latencyMs)} ms</span></div>
      <div class="ct-tile"><span class="muted small">Brokers</span><strong>${c.brokers.length} / ${c.clusterSize}</strong><span class="muted small">Camunda ${escapeHtml(c.gatewayVersion || "?")}</span></div>
      <div class="ct-tile"><span class="muted small">Partitions</span><strong>${c.partitionsCount}</strong><span class="muted small">${c.partitions.filter((p) => p.leaderNodeId != null).length} with a leader</span></div>
      <div class="ct-tile"><span class="muted small">Replication</span><strong>${c.replicationFactor}×</strong><span class="muted small">copies of each partition</span></div>
    </div>
    ${warnings}
    <div class="ct-grid">
      <div>
        <h4 class="small">Partitions</h4>
        <table class="small"><thead><tr><th>Partition</th><th>Replicas (broker: role)</th></tr></thead><tbody>
          ${c.partitions.map((p) => `<tr><td>${p.partitionId} ${p.healthy ? "" : '<span class="badge bad">needs attention</span>'}</td><td>${p.replicas.map((r) => `<span class="badge ${ROLE_BADGE[r.role] || "warn"}">${r.nodeId}: ${escapeHtml(r.role.toLowerCase())}${r.health === "HEALTHY" ? "" : ` (${escapeHtml(r.health.toLowerCase())})`}</span>`).join(" ") || '<span class="badge bad">no broker has it</span>'}</td></tr>`).join("")}
        </tbody></table>
        <h4 class="small">Brokers</h4>
        <table class="small"><thead><tr><th>Broker</th><th>Address</th><th>Version</th><th class="num">Leads</th></tr></thead><tbody>
          ${c.brokers.map((b) => `<tr><td>${b.nodeId}</td><td><code>${escapeHtml(b.address)}</code></td><td>${escapeHtml(b.version)}</td><td class="num">${b.leaderOf} of ${b.partitions}</td></tr>`).join("")}
        </tbody></table>
      </div>
      <div>
        <h4 class="small">Usage <span class="muted">(Camunda usage metrics)</span></h4>
        <table class="small"><thead><tr><th>Period</th><th class="num">Process instances</th><th class="num">Decisions</th><th class="num">Task assignees</th></tr></thead><tbody>${usage || '<tr><td colspan="4" class="muted">Not available.</td></tr>'}</tbody></table>
        <p class="muted small">Process instances started, decision instances evaluated (each table of a DRD counts) and distinct users who were assigned a user task.</p>
        <h4 class="small">How the app connects</h4>
        ${clientRows}
      </div>
    </div>`;
}

// ---------- Ops: customer messages (outbox) ----------

const SUBJECT_TYPE_LABEL = { ORDER: "Order", RETURN: "Return", SUBSCRIPTION: "Subscription", CASE: "Case" };

function loadOutbox() {
  const params = new URLSearchParams({ limit: "30" });
  if (state.outboxFilter) { params.set("subjectType", state.outboxFilter.subjectType); params.set("template", state.outboxFilter.template); }
  return api(`/notifications?${params}`).then((o) => { state.outbox = o; renderOutbox(); })
    .catch((e) => { $("outboxList").innerHTML = `<li class="bad-text small">${escapeHtml(e.message)}</li>`; });
}

function renderOutbox() {
  const o = state.outbox;
  const f = state.outboxFilter;
  $("outboxSummary").innerHTML = `<strong>${count.format(o.sent)}</strong> messages sent · ${o.duplicates ? `<span class="warn-text">${count.format(o.duplicates)} repeated jobs not sent again</span>` : "no job came twice"}`;
  $("outboxTemplates").innerHTML = `<button type="button" class="chip${f ? "" : " active"}" data-outbox-all>All</button>` + o.templates.map((t) => `
    <button type="button" class="chip${f && f.template === t.template && f.subjectType === t.subjectType ? " active" : ""}" data-outbox-subject="${escapeHtml(t.subjectType)}" data-outbox-template="${escapeHtml(t.template)}">${escapeHtml(t.template.toLowerCase().replaceAll("_", " "))} <span class="muted">${count.format(t.sent)}</span></button>`).join("");
  $("outboxTemplates").querySelectorAll("[data-outbox-template]").forEach((b) => b.addEventListener("click", () => {
    state.outboxFilter = { subjectType: b.dataset.outboxSubject, template: b.dataset.outboxTemplate };
    loadOutbox();
  }));
  $("outboxTemplates").querySelector("[data-outbox-all]").addEventListener("click", () => { state.outboxFilter = null; loadOutbox(); });
  $("outboxList").innerHTML = o.latest.map((m) => `
    <li class="outbox-item">
      <span class="muted small">${escapeHtml(ago(m.sentAt))}</span>
      ${m.subjectType === "ORDER" ? `<button type="button" class="link order-id" data-outbox-order="${escapeHtml(m.subjectId)}">${escapeHtml(m.subjectId)}</button>` : `<span class="small">${escapeHtml(SUBJECT_TYPE_LABEL[m.subjectType] || m.subjectType)} ${escapeHtml(m.subjectId)}</span>`}
      <span class="small">${escapeHtml(m.text)}</span>
      <span class="muted small">to ${escapeHtml(m.recipient || "?")}${m.duplicates ? ` · <span class="warn-text">job came ${m.duplicates + 1}×, sent once</span>` : ""}</span>
    </li>`).join("") || '<li class="muted small">No messages yet.</li>';
  $("outboxList").querySelectorAll("[data-outbox-order]").forEach((b) => b.addEventListener("click", () => { showView("orders"); select(b.dataset.outboxOrder); }));
}

function loadOrderNotifications() {
  const id = state.selectedId;
  if (!id || !$("dNotifications").open) return;
  api(`/orders/${encodeURIComponent(id)}/notifications`)
    .then((list) => {
      if (state.selectedId !== id) return;
      $("dNotificationsBody").innerHTML = `<ul class="stock-lines">${list.map((m) => `
        <li class="outbox-item">
          <span class="muted small">${escapeHtml(dateTime.format(new Date(m.sentAt)))}</span>
          <span class="badge info">${escapeHtml(m.template.toLowerCase().replaceAll("_", " "))}</span>
          <span class="small">${escapeHtml(m.text)}</span>
          <span class="muted small">to ${escapeHtml(m.recipient || "?")} · job ${escapeHtml(m.jobKey)} at ${escapeHtml(m.elementId || "")}${m.duplicates ? ` · <span class="warn-text">came ${m.duplicates + 1}×, sent once</span>` : ""}</span>
        </li>`).join("") || '<li class="muted small">Nothing sent yet.</li>'}</ul>`;
    })
    .catch((e) => { $("dNotificationsBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

// ---------- Order details: team notes ----------

/** Loaded once per order (and after a change), so typing is never interrupted by the refresh. */
function loadNotes() {
  const id = state.selectedId;
  api(`/orders/${encodeURIComponent(id)}/notes`)
    .then((notes) => { if (state.selectedId === id) renderNotes(notes); })
    .catch((e) => { if (state.selectedId === id && e.status !== 404) $("noteList").innerHTML = `<li class="small bad-text">${escapeHtml(e.message)}</li>`; });
}

function showNoteCount(n) {
  $("dNotesCount").hidden = n === 0;
  $("dNotesCount").textContent = n;
}

function renderNotes(notes) {
  showNoteCount(notes.length);
  if (notes.length) $("dNotes").open = true; // somebody wrote it down for whoever opens the order next
  $("noteList").innerHTML = notes.map((n) => `
    <li><span class="note-text">${escapeHtml(n.text)}</span>
      <div class="muted small">${escapeHtml(n.author)} · <span title="${escapeHtml(n.createdAt)}">${escapeHtml(ago(n.createdAt))}</span> ·
        <button type="button" class="link" data-note="${escapeHtml(n.noteId)}">Delete</button></div></li>`).join("");
}

function addNote(event) {
  event.preventDefault();
  const id = state.selectedId;
  const text = $("noteText").value.trim();
  if (!text) { $("noteText").focus(); return; }
  const author = $("noteAuthor").value.trim();
  if (author) localStorage.setItem("approverName", author);
  $("noteAdd").disabled = true;
  api(`/orders/${encodeURIComponent(id)}/notes`, { method: "POST", body: { text, author: author || null } })
    .then(() => { if (state.selectedId === id) { $("noteText").value = ""; loadNotes(); } loadNoteCounts(); })
    .catch((e) => toast(e.message, true))
    .finally(() => { $("noteAdd").disabled = false; });
}

function deleteNote(button) {
  if (!confirm("Delete this note? It can't be brought back.")) return;
  button.disabled = true;
  api(`/orders/${encodeURIComponent(state.selectedId)}/notes/${encodeURIComponent(button.dataset.note)}`, { method: "DELETE" })
    .then(() => { loadNotes(); loadNoteCounts(); })
    .catch((e) => { button.disabled = false; toast(e.message, true); });
}

// ---------- Tags ----------

/** Every tag in use, and the tags of the orders in the list. */
function loadTags() {
  const orderIds = [...new Set([...state.orders, ...state.tagged].map((o) => o.orderId))].slice(0, 200);
  Promise.all([api("/order-tags"), orderIds.length ? api("/orders/tags/find", { method: "POST", body: { orderIds } }) : {}])
    .then(([all, tags]) => {
      state.tags = tags;
      const names = all.map((t) => t.tag);
      if (state.tag && !names.includes(state.tag)) { state.tag = ""; state.tagged = []; }
      $("tagFilter").hidden = !all.length;
      const options = `<option value="">Any tag</option>${all.map((t) => `<option value="${escapeHtml(t.tag)}">${escapeHtml(t.tag)} (${t.orders})</option>`).join("")}`;
      if ($("tagFilter").dataset.options !== options) {
        $("tagFilter").innerHTML = options;
        $("tagFilter").dataset.options = options;
      }
      $("tagFilter").value = state.tag;
      $("tagList").innerHTML = names.map((t) => `<option value="${escapeHtml(t)}">`).join("");
      renderTable();
    })
    .catch(() => { /* only marks and a filter: the next change of the list asks again */ });
}

function loadTagged() {
  const tag = state.tag;
  return api(`/order-tags/${encodeURIComponent(tag)}/orders?limit=${ORDER_LIMIT}`)
    .then((orders) => { if (state.tag === tag) { state.tagged = orders; renderTable(); } })
    .catch((e) => toast(e.message, true));
}

function pickTag(tag) {
  state.tag = tag;
  state.tagged = [];
  renderTable();
  if (tag) loadTagged().then(loadTags);
}

function loadOrderTags() {
  const id = state.selectedId;
  api(`/orders/${encodeURIComponent(id)}/tags`)
    .then((tags) => { if (state.selectedId === id) renderTags(tags); })
    .catch(() => { /* the order itself reports what is wrong */ });
}

function renderTags(tags) {
  $("dTagList").innerHTML = tags.map((t) => `<span class="tag">${escapeHtml(t)}<button type="button" data-untag="${escapeHtml(t)}" aria-label="Remove the tag ${escapeHtml(t)}" title="Remove">×</button></span>`).join("");
}

function addTag(event) {
  event.preventDefault();
  const id = state.selectedId;
  const tag = $("tagText").value.trim();
  if (!tag) { $("tagText").focus(); return; }
  api(`/orders/${encodeURIComponent(id)}/tags`, { method: "POST", body: { tag } })
    .then((tags) => { if (state.selectedId === id) { $("tagText").value = ""; renderTags(tags); } loadTags(); })
    .catch((e) => toast(e.message, true));
}

function removeTag(button) {
  button.disabled = true;
  api(`/orders/${encodeURIComponent(state.selectedId)}/tags/${encodeURIComponent(button.dataset.untag)}`, { method: "DELETE" })
    .then(() => { loadOrderTags(); loadTags(); if (state.tag) loadTagged(); })
    .catch((e) => { button.disabled = false; toast(e.message, true); });
}

/** The marks in the order list. Asked again only when the list has other orders than last time. */
function loadNoteCounts() {
  const orderIds = state.orders.map((o) => o.orderId);
  state.noteIds = orderIds.join();
  if (!orderIds.length) return;
  api("/orders/notes/count", { method: "POST", body: { orderIds } })
    .then((counts) => { state.noteCounts = counts; renderTable(); })
    .catch(() => { /* only a mark: the next change of the list asks again */ });
}

// ---------- Ops: message subscriptions ----------

const MSG_KIND = { START: "starts an instance", EVENT_SUBPROCESS: "event sub-process", BOUNDARY: "boundary event", CATCH: "catch event", RECEIVE_TASK: "receive task" };

function loadMessages() {
  return api("/ops/messages").then((o) => { state.messages = o; renderMessages(); })
    .catch((e) => { $("msgEmpty").hidden = false; $("msgEmpty").innerHTML = `<p>${escapeHtml(e.message)}</p>`; });
}

function renderMessages() {
  const o = state.messages;
  $("msgEmpty").hidden = o.messages.length > 0;
  $("msgSummary").innerHTML = `${o.messages.length} messages · <strong>${count.format(o.waiting)}</strong> instances waiting or listening`;
  $("msgRows").innerHTML = o.messages.map((m) => `
    <tr>
      <td><code>${escapeHtml(m.messageName)}</code>${m.startsInstances ? ' <span class="badge info">start</span>' : ""}</td>
      <td class="small">${m.elements.map((u) => `${escapeHtml(u.elementName)} <span class="muted">(${escapeHtml(MSG_KIND[u.kind] || u.kind)})</span>`).join("<br>")}<div class="muted">${escapeHtml(m.processId)}</div></td>
      <td class="small"><code>${escapeHtml(m.correlationKey || "–")}</code></td>
      <td class="num">${m.startsInstances ? '<span class="muted">–</span>' : count.format(m.waiting)}${m.listensWhileRunning ? '<div class="muted small">every running instance</div>' : ""}</td>
      <td class="num">${count.format(m.received)}</td>
      <td class="small">${m.lastReceivedAt ? escapeHtml(ago(m.lastReceivedAt)) : '<span class="muted">never</span>'}</td>
    </tr>`).join("");
  $("msgRecent").innerHTML = o.recent.map((r) => `
    <li><code>${escapeHtml(r.messageName)}</code> ${messageKey(r)} → ${escapeHtml(r.elementName)} <span class="muted">(${escapeHtml(r.processId)}, ${escapeHtml(r.at ? ago(r.at) : "")})</span></li>`).join("")
    || '<li class="muted small">No message arrived yet.</li>';
  $("msgRecent").querySelectorAll("[data-msg-order]").forEach((b) => b.addEventListener("click", () => { showView("orders"); select(b.dataset.msgOrder); }));
  const sendable = [...new Set(o.messages.filter((m) => !m.startsInstances).map((m) => m.messageName))].sort();
  const current = $("msgName").value;
  if ($("msgName").options.length !== sendable.length) {
    $("msgName").innerHTML = sendable.map((n) => `<option>${escapeHtml(n)}</option>`).join("");
    $("msgName").value = sendable.includes(current) ? current : (sendable.includes("DeliveryConfirmed") ? "DeliveryConfirmed" : sendable[0] || "");
  }
}

/** The correlation key, as a link when it's an order id. */
function messageKey(r) {
  if (!r.correlationKey) return '<span class="muted">(no key)</span>';
  return /^ORD-[A-Z0-9]+$/.test(r.correlationKey)
    ? `<button type="button" class="link order-id" data-msg-order="${escapeHtml(r.correlationKey)}">${escapeHtml(r.correlationKey)}</button>`
    : `<span class="small">${escapeHtml(r.correlationKey)}</span>`;
}

function sendMessage(event) {
  event.preventDefault();
  let variables;
  const raw = $("msgVars").value.trim();
  if (raw) {
    try { variables = JSON.parse(raw); } catch { $("msgResult").innerHTML = '<span class="bad-text">Variables: not valid JSON.</span>'; return; }
    if (!variables || typeof variables !== "object" || Array.isArray(variables)) { $("msgResult").innerHTML = '<span class="bad-text">Variables: give a JSON object.</span>'; return; }
  }
  $("msgSend").disabled = true;
  api("/ops/messages/correlate", { method: "POST", body: { messageName: $("msgName").value, correlationKey: $("msgKey").value.trim(), variables } })
    .then((c) => {
      $("msgResult").innerHTML = `<span class="ok-text">Received by ${escapeHtml(c.processId)} instance ${escapeHtml(c.processInstanceKey)}</span>`
        + (c.orderId ? ` (order <button type="button" class="link order-id" data-msg-order="${escapeHtml(c.orderId)}">${escapeHtml(c.orderId)}</button>)` : "");
      $("msgResult").querySelectorAll("[data-msg-order]").forEach((b) => b.addEventListener("click", () => { showView("orders"); select(b.dataset.msgOrder); }));
      loadMessages();
      loadOps();
    })
    .catch((e) => { $("msgResult").innerHTML = `<span class="bad-text">${escapeHtml(e.message)}</span>`; })
    .finally(() => { $("msgSend").disabled = false; });
}

// ---------- Order details: process variables ----------

function loadVariables() {
  const id = state.selectedId;
  if (!id || !$("dVariables").open) return;
  api(`/orders/${encodeURIComponent(id)}/variables`)
    .then((v) => { if (state.selectedId === id) { state.variables = v; renderVariables(); } })
    .catch((e) => { $("dVariablesBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderVariables() {
  const v = state.variables;
  if (!v.available) {
    $("dVariablesBody").innerHTML = `<p class="small muted">${escapeHtml(v.message)}</p>`;
    return;
  }
  $("dVariablesBody").innerHTML = v.scopes.map((s) => `
    <div class="var-scope">
      <h4 class="small">${escapeHtml(s.name)} <span class="muted">${s.type && s.type !== "PROCESS" ? escapeHtml(s.type.toLowerCase().replaceAll("_", " ")) + " · " : ""}${escapeHtml(s.processId)}</span>
        <span class="badge ${s.active ? "ok" : "info"}">${s.active ? "running" : "ended"}</span></h4>
      ${s.variables.length ? `<table class="inner var-table"><tbody>${s.variables.map((x) => `
        <tr data-scope="${escapeHtml(s.scopeKey)}" data-name="${escapeHtml(x.name)}" data-key="${escapeHtml(x.variableKey)}">
          <td class="var-name"><code>${escapeHtml(x.name)}</code></td>
          <td class="var-value"><code>${escapeHtml(x.value)}</code>${x.truncated ? ' <button type="button" class="link" data-var-full>cut short: show all</button>' : ""}</td>
          <td class="var-action">${x.editable ? '<button type="button" data-var-edit>Change</button>' : `<span class="muted small" title="${escapeHtml(x.readOnlyReason || "")}">read-only</span>`}</td>
        </tr>`).join("")}</tbody></table>` : '<p class="muted small">No variables.</p>'}
    </div>`).join("") || '<p class="muted small">No variables.</p>';
}

function variableClick(event) {
  const row = event.target.closest("tr[data-name]");
  if (!row) return;
  const id = state.selectedId;
  const cell = row.querySelector(".var-value");
  if (event.target.matches("[data-var-full]")) {
    api(`/orders/${encodeURIComponent(id)}/variables/${row.dataset.key}`)
      .then((r) => { cell.innerHTML = `<code>${escapeHtml(r.value)}</code>`; })
      .catch((e) => toast(e.message, true));
  } else if (event.target.matches("[data-var-edit]")) {
    const current = cell.querySelector("code").textContent;
    cell.innerHTML = `<textarea rows="2" class="var-input" aria-label="New value of ${escapeHtml(row.dataset.name)} (JSON)">${escapeHtml(current)}</textarea>`;
    row.querySelector(".var-action").innerHTML = '<button type="button" class="primary" data-var-save>Save</button> <button type="button" data-var-cancel>Cancel</button>';
    cell.querySelector("textarea").focus();
  } else if (event.target.matches("[data-var-cancel]")) {
    renderVariables();
  } else if (event.target.matches("[data-var-save]")) {
    const value = cell.querySelector("textarea").value;
    event.target.disabled = true;
    api(`/orders/${encodeURIComponent(id)}/variables`, { method: "PUT", body: { scopeKey: row.dataset.scope, name: row.dataset.name, value } })
      .then(() => { toast(`${row.dataset.name} changed`); loadVariables(); })
      .catch((e) => { toast(e.message, true); event.target.disabled = false; });
  }
}

// ---------- Order details: the path on the diagram ----------

const diagramCache = {};

/** The BPMN of one deployed version, parsed; versions never change, so they are kept. */
function loadDiagram(processDefinitionKey) {
  if (!diagramCache[processDefinitionKey]) {
    diagramCache[processDefinitionKey] = fetch(new URL(`/ops/diagrams/${processDefinitionKey}`, location.origin), { headers: { Accept: "application/xml" } })
      .then((r) => { if (!r.ok) throw new Error(`Diagram: HTTP ${r.status}`); return r.text(); })
      .then(parseBpmn)
      .catch((e) => { delete diagramCache[processDefinitionKey]; throw e; });
  }
  return diagramCache[processDefinitionKey];
}

function loadPath(instanceKey) {
  const id = state.selectedId;
  if (!id || !$("dPath").open) return;
  const query = instanceKey ? `?instance=${encodeURIComponent(instanceKey)}` : "";
  api(`/orders/${encodeURIComponent(id)}/path${query}`)
    .then((p) => {
      if (!p.available) { $("dPathBody").innerHTML = `<p class="small muted">${escapeHtml(p.message)}</p>`; return null; }
      return loadDiagram(p.processDefinitionKey).then((model) => { if (state.selectedId === id) renderPath(p, model); });
    })
    .catch((e) => { $("dPathBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderPath(p, model) {
  const steps = {};
  p.steps.forEach((s) => {
    const count = s.completed + s.active + s.terminated;
    const cls = s.incident ? "incident" : s.active ? "active" : s.completed ? "done" : "terminated";
    const parts = [s.completed && `${s.completed} completed`, s.active && `${s.active} active`, s.terminated && `${s.terminated} terminated`].filter(Boolean);
    steps[s.elementId] = { cls, count, incident: s.incident, text: parts.join(", ") + (s.incident ? ` · incident: ${s.incident}` : "") };
  });
  const active = p.steps.filter((s) => s.active);
  const incidents = p.steps.filter((s) => s.incident);
  $("dPathBody").innerHTML = `
    ${p.instances.length > 1 ? `<div class="chips path-tabs">${p.instances.map((i) => `
      <button type="button" class="chip${i.processInstanceKey === p.processInstanceKey ? " active" : ""}" data-path-instance="${escapeHtml(i.processInstanceKey)}">${escapeHtml(i.processId)} v${escapeHtml(i.version)}${i.depth ? ' <span class="muted">(called)</span>' : ""}</button>`).join("")}</div>` : ""}
    <p class="small">${escapeHtml(p.processId)} v${escapeHtml(p.version)} (${escapeHtml((p.state || "").toLowerCase())}): ${p.steps.length} elements reached, ${p.flows.length} sequence flows taken
      ${active.length ? `<br>Now at: <strong>${active.map((s) => escapeHtml(s.name)).join(", ")}</strong>` : ""}
      ${incidents.length ? `<br><span class="bad-text">Incident at ${incidents.map((s) => `${escapeHtml(s.name)}: ${escapeHtml(s.incident)}`).join("; ")}</span>` : ""}
      ${p.truncated ? '<br><span class="bad-text">Very long history: only the first 1000 element instances are drawn.</span>' : ""}</p>
    <div class="row-actions"><button type="button" id="dPathZoom">${state.pathZoom ? "Fit" : "Actual size"}</button></div>
    <div class="hm-diagram path-diagram">${drawDiagram(model, {}, null, { steps, flows: new Set(p.flows), zoom: state.pathZoom })}</div>
    <p class="small path-legend"><span class="key done"></span> completed <span class="key active"></span> active <span class="key incident"></span> incident <span class="key terminated"></span> terminated <span class="key flow"></span> flow taken · ×n: reached n times (loops, multi-instance)</p>`;
  $("dPathBody").querySelectorAll("[data-path-instance]").forEach((b) => b.addEventListener("click", () => loadPath(b.dataset.pathInstance)));
  $("dPathZoom").addEventListener("click", () => {
    state.pathZoom = !state.pathZoom;
    renderPath(p, model);
    if (state.pathZoom) {
      // Scroll to where the instance is now (or to its last step)
      const box = $("dPathBody").querySelector(".path-diagram");
      const target = box.querySelector(".path-active, .path-incident") || [...box.querySelectorAll(".path-done")].pop();
      if (target) {
        const r = target.getBoundingClientRect(), b = box.getBoundingClientRect();
        box.scrollLeft += r.left - b.left - b.width / 2;
        box.scrollTop += r.top - b.top - b.height / 2;
      }
    }
  });
}

// ---------- Heatmap tab: cycle times ----------

// ---------- Heatmap tab: started and finished per hour or day ----------

const TP_SERIES = [["started", "Started", "tp-started"], ["completed", "Completed", "tp-completed"], ["cancelled", "Cancelled", "tp-cancelled"]];

function loadThroughput() {
  const processId = state.hmProcess;
  const window_ = $("tpWindow").value;
  const params = new URLSearchParams({ window: window_, zone: Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC" });
  $("tpBody").classList.add("tp-loading"); // the old charts stay until the new ones are there
  return api(`/ops/throughput/${encodeURIComponent(processId)}?${params}`)
    .then((r) => { if (processId === state.hmProcess && window_ === $("tpWindow").value) { state.tp = r; renderThroughput(); } })
    .catch((e) => { state.tp = null; $("tpBody").innerHTML = `<p class="bad-text small">${escapeHtml(e.message)}</p>`; })
    .finally(() => $("tpBody").classList.remove("tp-loading"));
}

const tpHour = new Intl.DateTimeFormat("en", { hour: "2-digit", minute: "2-digit", hourCycle: "h23" });
const tpDay = new Intl.DateTimeFormat("en", { month: "short", day: "numeric" });
const tpWeekday = new Intl.DateTimeFormat("en", { weekday: "short", month: "short", day: "numeric" });

function tpLabel(r, b, long) {
  const from = new Date(b.from);
  if (r.window !== "DAY") return long ? tpWeekday.format(from) : tpDay.format(from);
  return long ? `${tpWeekday.format(from)}, ${tpHour.format(from)}–${tpHour.format(new Date(b.to))}` : tpHour.format(from);
}

/** 0 and up to 4 clean steps that reach the maximum (whole numbers: these are counts). */
function countTicks(max) {
  const raw = Math.max(1, max) / 4;
  const power = 10 ** Math.floor(Math.log10(raw));
  const step = Math.max(1, [1, 2, 2.5, 5, 10].map((m) => m * power).find((v) => v >= raw && (v >= 1 ? Number.isInteger(v) : true)));
  const ticks = [];
  for (let v = 0; v < Math.max(1, max) + step; v += step) { ticks.push(v); if (v >= max && v > 0) break; }
  return ticks;
}

function renderThroughput() {
  const r = state.tp;
  if (!r) return;
  const change = r.runningNow - r.runningBefore;
  const body = $("tpBody");
  const tableOpen = body.querySelector("details")?.open;
  // The tab refreshes by itself: keep what the reader points at or has the focus on
  const focused = document.activeElement === $("tpCharts");
  const at = state.tpAt;
  body.innerHTML = `
    <div class="ct-tiles">
      <div class="ct-tile"><span class="muted small">Started</span><strong>${count.format(r.started)}</strong></div>
      <div class="ct-tile"><span class="muted small">Completed</span><strong>${count.format(r.completed)}</strong></div>
      <div class="ct-tile"><span class="muted small">Cancelled</span><strong>${count.format(r.cancelled)}</strong></div>
      <div class="ct-tile"><span class="muted small">In progress now</span><strong>${count.format(r.runningNow)}</strong><span class="muted small">${change > 0 ? "+" : change < 0 ? "−" : "±"}${count.format(Math.abs(change))} since the window began</span></div>
    </div>
    <div class="tp-charts" id="tpCharts" tabindex="0" role="group" aria-label="Charts per ${r.window === "DAY" ? "hour" : "day"}. Left and right arrow keys read one ${r.window === "DAY" ? "hour" : "day"} after the other; the table below has every number.">
      <div class="tp-title small"><strong>Started and ended per ${r.window === "DAY" ? "hour" : "day"}</strong>
        <span class="tp-legend">${TP_SERIES.map(([, label, css]) => `<span><i class="${css}"></i>${label}</span>`).join("")}</span></div>
      <div id="tpFlow"></div>
      <div class="tp-title small"><strong>In progress at the end of each ${r.window === "DAY" ? "hour" : "day"}</strong></div>
      <div id="tpRunning"></div>
      <div class="tp-tip small" id="tpTip" role="status" hidden></div>
    </div>
    <details class="tp-table" ${tableOpen ? "open" : ""}><summary class="small">Show the numbers as a table</summary>
      <div class="table-wrap"><table class="small"><thead><tr><th>${r.window === "DAY" ? "Hour" : "Day"}</th><th class="num">Started</th><th class="num">Completed</th><th class="num">Cancelled</th><th class="num">In progress at the end</th></tr></thead><tbody>
        ${r.buckets.map((b, i) => `<tr><td>${escapeHtml(tpLabel(r, b, true))}${i === r.buckets.length - 1 ? ' <span class="muted">so far</span>' : ""}</td><td class="num">${count.format(b.started)}</td><td class="num">${count.format(b.completed)}</td><td class="num">${count.format(b.cancelled)}</td><td class="num">${count.format(b.runningAtEnd)}</td></tr>`).join("")}
      </tbody></table></div></details>`;
  drawThroughput();
  const charts = $("tpCharts");
  charts.addEventListener("pointermove", (e) => showThroughputTip(tpIndexAt(e.clientX)));
  charts.addEventListener("pointerleave", () => showThroughputTip(null));
  charts.addEventListener("blur", () => showThroughputTip(null));
  charts.addEventListener("focus", () => { if (charts.matches(":focus-visible")) showThroughputTip(r.buckets.length - 1); });
  charts.addEventListener("keydown", (e) => {
    const step = { ArrowLeft: -1, ArrowRight: 1 }[e.key];
    if (e.key === "Escape") showThroughputTip(null);
    if (!step) return;
    e.preventDefault();
    const current = state.tpAt ?? (step > 0 ? -1 : r.buckets.length);
    showThroughputTip(Math.min(r.buckets.length - 1, Math.max(0, current + step)));
  });
  if (focused) charts.focus({ preventScroll: true });
  showThroughputTip(at != null && at < r.buckets.length ? at : null);
}

const TP = { left: 46, right: 14, top: 24, flow: 170, running: 120, axis: 20 };

function drawThroughput() {
  const r = state.tp;
  const width = Math.max(280, Math.floor($("tpFlow").clientWidth));
  const n = r.buckets.length;
  const band = (width - TP.left - TP.right) / n;
  state.tpWidth = width;
  const mid = (i) => TP.left + band * (i + 0.5);
  const every = Math.max(1, Math.ceil((r.window === "DAY" ? 44 : 50) / band));
  // Counted back from the newest, which always has its label
  const xLabels = (height) => r.buckets.map((b, i) => (n - 1 - i) % every ? ""
    : `<text x="${mid(i)}" y="${height - 5}" text-anchor="middle">${escapeHtml(tpLabel(r, b))}</text>`).join("");
  const frame = (ticks, y) => ticks.map((v) => `<line class="${v ? "tp-grid" : "tp-base"}" x1="${TP.left}" x2="${width - TP.right}" y1="${y(v)}" y2="${y(v)}"></line>
    <text x="${TP.left - 8}" y="${y(v) + 4}" text-anchor="end">${count.format(v)}</text>`).join("");
  const svg = (height, label, inner) => `<svg class="tp-svg" width="${width}" height="${height}" viewBox="0 0 ${width} ${height}" role="img" aria-label="${escapeHtml(label)}">${inner}</svg>`;

  const flowTicks = countTicks(Math.max(...r.buckets.map((b) => Math.max(b.started, b.completed + b.cancelled))));
  const flowTop = flowTicks[flowTicks.length - 1];
  const flowHeight = TP.flow + TP.top + TP.axis;
  const yFlow = (v) => TP.top + TP.flow * (1 - v / flowTop);
  const thick = Math.max(2, Math.min(24, (band * 0.76 - 2) / 2));
  // A column: round at its data end, square at the baseline
  const column = (x, from, to, css, round) => {
    if (to <= from) return "";
    const y0 = yFlow(from) - (from > 0 ? 2 : 0); // 2px of surface between the stacked parts
    const y1 = Math.min(yFlow(to), y0 - 1);
    const c = round ? Math.min(4, thick / 2, y0 - y1) : 0;
    return `<path class="${css}" d="M${x},${y0}V${y1 + c}Q${x},${y1} ${x + c},${y1}H${x + thick - c}Q${x + thick},${y1} ${x + thick},${y1 + c}V${y0}Z"></path>`;
  };
  $("tpFlow").innerHTML = svg(flowHeight, `Started ${r.started}, completed ${r.completed}, cancelled ${r.cancelled}`, `${frame(flowTicks, yFlow)}
    ${r.buckets.map((b, i) => `<g class="tp-bucket" data-tp="${i}">
      ${column(mid(i) - thick - 1, 0, b.started, "tp-started", true)}
      ${column(mid(i) + 1, 0, b.completed, "tp-completed", !b.cancelled)}
      ${column(mid(i) + 1, b.completed, b.completed + b.cancelled, "tp-cancelled", true)}</g>`).join("")}${xLabels(flowHeight)}`);

  const runTicks = countTicks(Math.max(...r.buckets.map((b) => b.runningAtEnd)));
  const runTop = runTicks[runTicks.length - 1];
  const runHeight = TP.running + TP.top + TP.axis;
  const yRun = (v) => TP.top + TP.running * (1 - v / runTop);
  const line = r.buckets.map((b, i) => `${mid(i)},${yRun(b.runningAtEnd)}`).join("L");
  const last = r.buckets[n - 1];
  $("tpRunning").innerHTML = svg(runHeight, `In progress now: ${r.runningNow}`, `${frame(runTicks, yRun)}
    <path class="tp-area" d="M${mid(0)},${yRun(0)}L${line}L${mid(n - 1)},${yRun(0)}Z"></path><path class="tp-line" d="M${line}"></path>
    <line class="tp-cross" id="tpCross" y1="${TP.top}" y2="${yRun(0)}" hidden></line>
    <circle class="tp-dot" id="tpDot" r="4.5" hidden></circle>
    <circle class="tp-dot" r="4.5" cx="${mid(n - 1)}" cy="${yRun(last.runningAtEnd)}"></circle>
    <text class="tp-end" x="${Math.min(mid(n - 1) + 12, width - 2)}" y="${yRun(last.runningAtEnd) - 10}" text-anchor="end">${count.format(last.runningAtEnd)}</text>${xLabels(runHeight)}`);
  state.tpPlace = { mid, yRun, band, gap: thick + 12 };
}

function tpIndexAt(clientX) {
  const { band } = state.tpPlace;
  const i = Math.floor((clientX - $("tpFlow").getBoundingClientRect().left - TP.left) / band);
  return i >= 0 && i < state.tp.buckets.length ? i : null;
}

function showThroughputTip(i) {
  state.tpAt = i;
  const tip = $("tpTip");
  if (!tip || !$("tpCross")) return;
  document.querySelectorAll("#tpFlow [data-tp]").forEach((g) => g.classList.toggle("tp-off", i != null && Number(g.dataset.tp) !== i));
  [tip, $("tpCross"), $("tpDot")].forEach((el) => el.toggleAttribute("hidden", i == null));
  if (i == null) return;
  const r = state.tp;
  const b = r.buckets[i];
  const { mid, yRun, gap } = state.tpPlace;
  $("tpCross").setAttribute("x1", mid(i));
  $("tpCross").setAttribute("x2", mid(i));
  $("tpDot").setAttribute("cx", mid(i));
  $("tpDot").setAttribute("cy", yRun(b.runningAtEnd));
  tip.innerHTML = `<div class="muted">${escapeHtml(tpLabel(r, b, true))}${i === r.buckets.length - 1 ? " so far" : ""}</div>
    ${TP_SERIES.map(([key, label, css]) => `<div><i class="${css}"></i><strong>${count.format(b[key])}</strong> ${label.toLowerCase()}</div>`).join("")}
    <div><i class="tp-run"></i><strong>${count.format(b.runningAtEnd)}</strong> in progress at the end</div>`;
  const right = mid(i) + gap + tip.offsetWidth > state.tpWidth;
  tip.style.left = `${Math.max(0, right ? mid(i) - gap - tip.offsetWidth : mid(i) + gap)}px`;
}

function loadCycleTimes() {
  const processId = state.hmProcess;
  const params = new URLSearchParams({ window: $("ctWindow").value });
  const target = $("ctTarget").value.trim();
  if (target) {
    if (!/^\d+$/.test(target) || +target < 1 || +target > 43200) { $("ctBody").innerHTML = '<p class="bad-text small">Target: whole minutes, 1 to 43200.</p>'; return Promise.resolve(); }
    params.set("targetMinutes", target);
  }
  return api(`/ops/cycle-times/${encodeURIComponent(processId)}?${params}`)
    .then((r) => { if (processId === state.hmProcess) { state.ct = r; renderCycleTimes(); } })
    .catch((e) => { $("ctBody").innerHTML = `<p class="bad-text small">${escapeHtml(e.message)}</p>`; });
}

function ctOrder(i) {
  return i.orderId
    ? `<button type="button" class="link order-id" data-ct-order="${escapeHtml(i.orderId)}">${escapeHtml(i.orderId)}</button>`
    : `<span class="muted small">instance ${escapeHtml(i.processInstanceKey)}</span>`;
}

function renderCycleTimes() {
  const r = state.ct;
  const s = r.stats;
  if (!r.completed && !r.running) {
    $("ctBody").innerHTML = '<p class="muted small">No instance completed in this window, and none is running.</p>';
    return;
  }
  const maxBucket = Math.max(1, ...r.distribution.map((b) => b.count));
  const totalStep = Math.max(1, ...r.steps.map((x) => x.totalMs));
  const tile = (label, value, sub = "") => `<div class="ct-tile"><span class="muted small">${label}</span><strong>${value}</strong>${sub ? `<span class="small muted">${sub}</span>` : ""}</div>`;
  $("ctBody").innerHTML = `
    <div class="ct-tiles">
      ${tile("Completed", count.format(r.completed), r.terminated ? `${count.format(r.terminated)} cancelled in Camunda` : "")}
      ${tile("Median (p50)", duration(s.p50Ms))}
      ${tile("p90", duration(s.p90Ms), `p95 ${duration(s.p95Ms)}`)}
      ${tile("Longest", duration(s.maxMs), `average ${duration(s.avgMs)}`)}
      ${tile("Running now", count.format(r.running), r.runningOverP90 ? `<span class="warn-text">${count.format(r.runningOverP90)} older than p90</span>` : "")}
      ${r.targetMinutes ? tile(`Within ${r.targetMinutes} min`, s.measured ? `${Math.round((100 * r.withinTarget) / s.measured)} %` : "–", `${count.format(r.withinTarget)} of ${count.format(s.measured)}`) : ""}
    </div>
    ${r.instancesTruncated ? `<p class="muted small">Measured on the latest ${count.format(s.measured)} completed instances; the steps over the same period.</p>` : ""}
    ${r.stepsTruncated ? '<p class="muted small">Steps: the latest 10,000 per type are measured.</p>' : ""}
    <div class="ct-grid">
      <div>
        <h4 class="small">Distribution</h4>
        <ul class="ct-dist">${r.distribution.map((b) => `<li><span>${escapeHtml(b.label)}</span><progress max="${maxBucket}" value="${b.count}"></progress><span class="num">${b.count || ""}</span></li>`).join("")}</ul>
        <h4 class="small">By outcome (end event)</h4>
        <table class="inner"><thead><tr><th>Outcome</th><th class="num">Count</th><th class="num">p50</th><th class="num">p90</th></tr></thead>
          <tbody>${r.outcomes.map((o) => `<tr><td class="small">${escapeHtml(o.name)}</td><td class="num">${o.count}</td><td class="num small">${duration(o.p50Ms)}</td><td class="num small">${duration(o.p90Ms)}</td></tr>`).join("") || '<tr><td colspan="4" class="muted small">None</td></tr>'}</tbody></table>
      </div>
      <div>
        <h4 class="small">Where the time goes (steps, by total time)</h4>
        <table class="inner"><thead><tr><th>Step</th><th class="num">Count</th><th class="num">p50</th><th class="num">p90</th><th class="num">Longest</th><th>Share</th></tr></thead>
          <tbody>${r.steps.map((x) => `<tr><td class="small">${escapeHtml(x.name)}<div class="muted">${escapeHtml(x.type.toLowerCase().replaceAll("_", " "))}</div></td><td class="num">${x.count}</td><td class="num small">${duration(x.p50Ms)}</td><td class="num small">${duration(x.p90Ms)}</td><td class="num small">${duration(x.maxMs)}</td><td><progress max="${totalStep}" value="${x.totalMs}"></progress></td></tr>`).join("") || '<tr><td colspan="6" class="muted small">None</td></tr>'}</tbody></table>
        <h4 class="small">Slowest completed</h4>
        <ul class="stock-lines">${r.slowest.map((i) => `<li>${ctOrder(i)} <strong>${duration(i.durationMs)}</strong> <span class="muted small">${escapeHtml(i.outcome || "")} · ended ${escapeHtml(ago(i.endedAt))}</span></li>`).join("") || '<li class="muted small">None</li>'}</ul>
        <h4 class="small">Running longest</h4>
        <ul class="stock-lines">${r.oldestRunning.map((i) => `<li>${ctOrder(i)} <strong>${duration(i.durationMs)}</strong> <span class="muted small">so far${s.p90Ms && i.durationMs > s.p90Ms ? ' · <span class="warn-text">over p90</span>' : ""}</span></li>`).join("") || '<li class="muted small">None running.</li>'}</ul>
      </div>
    </div>`;
  $("ctBody").querySelectorAll("[data-ct-order]").forEach((b) => b.addEventListener("click", () => { showView("orders"); select(b.dataset.ctOrder); }));
}

function loadOrderMessages() {
  const id = state.selectedId;
  if (!id || !$("dMessages").open) return;
  api(`/orders/${encodeURIComponent(id)}/messages`)
    .then((m) => { if (state.selectedId === id) renderOrderMessages(m); })
    .catch((e) => { $("dMessagesBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderOrderMessages(m) {
  if (!m.available) {
    $("dMessagesBody").innerHTML = `<p class="small muted">${escapeHtml(m.message)}</p>`;
    return;
  }
  const waits = m.waiting.filter((w) => w.kind !== "EVENT_SUBPROCESS");
  const listens = m.waiting.filter((w) => w.kind === "EVENT_SUBPROCESS");
  const line = (w) => `<li><code>${escapeHtml(w.messageName)}</code> with key <strong>${escapeHtml(w.correlationKey)}</strong> at ${escapeHtml(w.elementName)} <span class="muted small">(${escapeHtml(w.processId)}${w.since ? `, since ${escapeHtml(ago(w.since))}` : ""})</span></li>`;
  $("dMessagesBody").innerHTML = `
    <h4 class="small">Waits for</h4>
    <ul class="stock-lines">${waits.map(line).join("") || '<li class="muted small">Nothing: the order is not waiting for a message.</li>'}</ul>
    ${listens.length ? `<h4 class="small">Can receive at any time</h4><ul class="stock-lines">${listens.map(line).join("")}</ul>` : ""}
    <h4 class="small">Received</h4>
    <ul class="stock-lines">${m.received.map((r) => `<li><code>${escapeHtml(r.messageName)}</code> → ${escapeHtml(r.elementName)} <span class="muted small">(${escapeHtml(r.processId)}, ${escapeHtml(r.at ? dateTime.format(new Date(r.at)) : "")})</span></li>`).join("") || '<li class="muted small">No message yet.</li>'}</ul>`;
}

// ---------- Decisions: evaluations and rule hits ----------

function loadDecisions() {
  return api("/ops/decisions").then((list) => {
    state.decisions = list;
    if (!state.decisionId && list.length) state.decisionId = list[0].decisionId;
    renderDecisionList();
    loadDecision();
  }).catch((e) => { $("decList").innerHTML = `<li class="bad-text small">${escapeHtml(e.message)}</li>`; });
}

function renderDecisionList() {
  $("decList").innerHTML = state.decisions.map((d) => `
    <li><button type="button" class="dec-item${d.decisionId === state.decisionId ? " active" : ""}" data-decision="${escapeHtml(d.decisionId)}">
      <strong>${escapeHtml(d.name || d.decisionId)}</strong>
      <span class="muted small"><code>${escapeHtml(d.decisionId)}</code> v${d.version}</span>
      <span class="small">${count.format(d.evaluations)} evaluations${d.failed ? ` · <span class="bad-text">${count.format(d.failed)} failed</span>` : ""}${d.lastEvaluatedAt ? ` · last ${escapeHtml(ago(d.lastEvaluatedAt))}` : ""}</span>
    </button></li>`).join("");
  $("decList").querySelectorAll("[data-decision]").forEach((b) => b.addEventListener("click", () => {
    state.decisionId = b.dataset.decision;
    renderDecisionList();
    loadDecision();
  }));
}

function loadDecision() {
  const id = state.decisionId;
  if (!id) return;
  $("decDetail").innerHTML = '<p class="muted small">Fetching the latest evaluations…</p>';
  api(`/ops/decisions/${encodeURIComponent(id)}?sample=${$("decSample").value}`)
    .then((d) => { if (state.decisionId === id) renderDecision(d); })
    .catch((e) => { $("decDetail").innerHTML = `<p class="bad-text">${escapeHtml(e.message)}</p>`; });
  if (state.trialId !== id) loadTrial(id);
}

// ---------- Decisions: try one with your own inputs ----------

/** The versions and variables of a decision, filled with the values of its latest evaluation or of an order's. */
function loadTrial(id, orderId) {
  return api(`/ops/decisions/${encodeURIComponent(id)}/try${orderId ? `?orderId=${encodeURIComponent(orderId)}` : ""}`).then((f) => {
    if (state.decisionId !== id) return;
    const fresh = state.trialId !== id;
    state.trialId = id;
    $("decTrial").hidden = false;
    if (fresh) {
      const options = f.versions.map((v, i) => `<option value="${v}">v${v}${i === 0 ? " (newest)" : ""}</option>`).join("");
      $("trialVersion").innerHTML = options;
      $("trialCompare").innerHTML = `<option value="">nothing</option>${options}`;
      $("trialOrder").value = "";
    }
    $("trialIntro").textContent = f.from == null
      ? "No process evaluated this decision yet: fill in the values yourself."
      : `The values are those of ${orderId ? orderId : "the process instance that evaluated it last"} (instance ${f.from}, on v${f.fromVersion}). Change them, or pick another version to see what it would decide.`;
    $("trialValues").value = JSON.stringify(f.example, null, 2);
    $("trialVars").innerHTML = f.variables.map((v) => `<li><code>${escapeHtml(v.name)}</code> is read by ${v.usedIn.map((e) => `<code>${escapeHtml(e)}</code>`).join(", ")}</li>`).join("");
    $("trialResult").innerHTML = "";
    markTrialRules([]);
  }).catch((e) => {
    if (orderId) { toast(e.message, true); return; }
    $("decTrial").hidden = true;
  });
}

function runTrial(event) {
  event.preventDefault();
  let variables;
  try {
    variables = JSON.parse($("trialValues").value || "{}");
    if (variables === null || typeof variables !== "object" || Array.isArray(variables)) throw new Error("it must be an object: { \"name\": value }");
  } catch (e) {
    $("trialResult").innerHTML = `<p class="small bad-text">The variables aren't valid JSON: ${escapeHtml(e.message)}</p>`;
    return;
  }
  const id = state.trialId;
  const body = { version: Number($("trialVersion").value), variables };
  if ($("trialCompare").value) body.compareWith = Number($("trialCompare").value);
  $("trialRun").disabled = true;
  api(`/ops/decisions/${encodeURIComponent(id)}/try`, { method: "POST", body })
    .then((r) => { if (state.decisionId === id) renderTrial(r); })
    .catch((e) => { $("trialResult").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; })
    .finally(() => { $("trialRun").disabled = false; });
}

function renderTrial(r) {
  const pretty = (value) => { try { return JSON.stringify(JSON.parse(value), null, 2); } catch { return String(value); } };
  const step = (d) => `<li><strong>${escapeHtml(d.name || d.decisionId)}</strong>
      <div class="small">${d.inputs.map((i) => `${escapeHtml(i.name)} = <code>${escapeHtml(i.value)}</code>`).join(" · ")}</div>
      <div class="small">${d.rules.length
        ? `rule ${d.rules.map((x) => `<strong>${x.index}</strong>`).join(", ")} matched → <code>${escapeHtml(d.output)}</code>`
        : `<span class="warn-text">no rule matched</span> → <code>${escapeHtml(d.output)}</code>`}</div></li>`;
  $("trialResult").innerHTML = `
    ${r.same == null ? "" : r.same ? '<p class="callout ok">Both versions decide the same.</p>' : '<p class="callout info">The versions decide differently.</p>'}
    <div class="trial-runs">${r.runs.map((run) => `<div class="trial-run">
      <h4 class="small">v${run.version}</h4>
      ${run.failure ? `<p class="small bad-text">Failed in <code>${escapeHtml(run.failedDecisionId)}</code>: ${escapeHtml(run.failure)}</p>` : `<pre class="inc-message">${escapeHtml(pretty(run.output))}</pre>`}
      <ol class="decision-chain">${run.decisions.map(step).join("")}</ol></div>`).join("")}</div>`;
  const newest = r.runs.find((run) => String(run.version) === $("trialVersion").options[0].value);
  const decided = newest?.decisions.find((d) => d.decisionId === r.decisionId);
  markTrialRules(decided ? decided.rules.map((x) => x.ruleId) : []);
}

/** The rules the trial matched, marked in the table above (which shows the newest version). */
function markTrialRules(ruleIds) {
  state.trialRules = new Set(ruleIds);
  document.querySelectorAll("#decDetail [data-rule]").forEach((tr) => tr.classList.toggle("trial-hit", state.trialRules.has(tr.dataset.rule)));
}

function renderDecision(d) {
  const evaluated = d.sampled - d.failures.length;
  const most = Math.max(1, ...d.rules.map((r) => r.hits), d.noMatch);
  const pct = (n) => evaluated ? `${Math.round((100 * n) / evaluated)}%` : "–";
  const collect = d.hitPolicy.startsWith("COLLECT") || d.hitPolicy === "RULE ORDER" || d.hitPolicy === "OUTPUT ORDER";
  const versions = Object.entries(d.sampledVersions);
  $("decDetail").innerHTML = `
    <h3>${escapeHtml(d.name || d.decisionId)} <span class="muted small"><code>${escapeHtml(d.decisionId)}</code> · newest v${d.version} · hit policy ${escapeHtml(d.hitPolicy)}</span></h3>
    <p class="small">${count.format(d.evaluations)} evaluations in all${d.failed ? `, <span class="bad-text">${count.format(d.failed)} failed</span>` : ""}.
      ${d.sampled ? `The latest ${d.sampled} (${escapeHtml(dateTime.format(new Date(d.sampleFrom)))} to ${escapeHtml(dateTime.format(new Date(d.sampleTo)))})${versions.length > 1 || (versions[0] && Number(versions[0][0]) !== d.version) ? ` ran on ${versions.map(([v, n]) => `v${v} (${n})`).join(", ")}` : ""}:` : "Not evaluated yet."}
      ${collect ? "With this hit policy several rules can match one evaluation." : ""}</p>
    ${d.rules.length === 0 ? '<p class="muted small">Not a decision table: there are no rules to count.</p>' : `
    <div class="table-wrap">
      <table class="dec-table">
        <thead><tr><th class="num">#</th>${d.inputLabels.map((l) => `<th class="in">${escapeHtml(l)}</th>`).join("")}${d.outputLabels.map((l) => `<th class="out">${escapeHtml(l)}</th>`).join("")}<th>Matched</th></tr></thead>
        <tbody>
          ${d.rules.map((r) => `
          <tr data-rule="${escapeHtml(r.ruleId)}" class="${r.hits === 0 && evaluated ? "never" : ""}${state.trialRules?.has(r.ruleId) ? " trial-hit" : ""}" title="${escapeHtml(r.description || r.ruleId)}">
            <td class="num muted">${r.index}</td>
            ${r.inputs.map((t) => `<td class="in"><code>${escapeHtml(t)}</code></td>`).join("")}
            ${r.outputs.map((t) => `<td class="out"><code>${escapeHtml(t)}</code></td>`).join("")}
            <td class="hits"><progress max="${most}" value="${r.hits}"></progress> ${r.hits} <span class="muted small">${pct(r.hits)}</span>${r.hits === 0 && evaluated ? ' <span class="badge warn">never matched</span>' : ""}</td>
          </tr>`).join("")}
          <tr class="nomatch">
            <td></td><td colspan="${d.inputLabels.length + d.outputLabels.length}" class="small">${collect ? "No rule matched (nothing applied)" : "No rule matched (the result was null)"}</td>
            <td class="hits"><progress max="${most}" value="${d.noMatch}"></progress> ${d.noMatch} <span class="muted small">${pct(d.noMatch)}</span></td>
          </tr>
        </tbody>
      </table>
    </div>`}
    ${Object.keys(d.olderRuleHits).length ? `<p class="small muted">Rules of older versions that the newest one no longer has: ${Object.entries(d.olderRuleHits).map(([id, n]) => `${escapeHtml(id)} (${n})`).join(", ")}</p>` : ""}
    ${d.results.length ? `
    <h4 class="small">Results</h4>
    <ul class="dec-results">${d.results.map((r) => `<li><progress max="${d.results[0].count}" value="${r.count}"></progress><span class="num">${r.count}</span> <code>${escapeHtml(r.result)}</code></li>`).join("")}</ul>` : ""}
    ${d.failures.length ? `
    <h4 class="small bad-text">Failed evaluations</h4>
    <ul class="stock-lines">${d.failures.map((f) => `<li class="small">${escapeHtml(ago(f.at))} · v${f.version}: <span class="bad-text">${escapeHtml(f.message || "")}</span></li>`).join("")}</ul>` : ""}`;
}

// ---------- Ops: shipping rates (DMN versions) ----------

const ZONE_LABEL = { DOMESTIC: "Germany", EU: "EU", WORLD: "World", "-": "any" };

function loadRates() {
  return Promise.all([api("/shipping/rates"), api("/shipping/rates/versions?limit=10")])
    .then(([rates, versions]) => { state.rates = rates; state.rateVersions = versions; state.ratesDirty = false; renderRates(); })
    .catch((e) => { $("rateEmpty").hidden = false; $("rateEmpty").innerHTML = `<p>${escapeHtml(e.message)}</p>`; });
}

function renderRates() {
  const r = state.rates;
  $("rateEmpty").hidden = true;
  $("rateRows").innerHTML = r.rules.map((rule) => `
    <tr data-rule="${escapeHtml(rule.ruleId)}" title="${escapeHtml(rule.description || rule.ruleId)}">
      <td class="num muted">${rule.index}</td>
      <td>${escapeHtml(ZONE_LABEL[rule.zone] || rule.zone)}</td>
      <td>${escapeHtml(rule.size === "-" ? "any" : rule.size.toLowerCase())}</td>
      <td>${rule.express === "true" ? "yes" : rule.express === "-" ? "any" : "no"}</td>
      <td><input name="carrier" maxlength="30" value="${escapeHtml(rule.carrier)}" aria-label="Carrier, row ${rule.index}"></td>
      <td><input name="service" maxlength="30" value="${escapeHtml(rule.service)}" aria-label="Service, row ${rule.index}"></td>
      <td class="num"><input name="cost" type="number" min="0" max="999.99" step="0.01" value="${escapeHtml(rule.cost.toFixed(2))}" aria-label="Cost, row ${rule.index}"></td>
      <td class="num"><input name="days" type="number" min="1" max="60" step="1" value="${escapeHtml(rule.days)}" aria-label="Days, row ${rule.index}"></td>
    </tr>`).join("");
  $("rateDeploy").textContent = `Deploy as version ${r.version + 1}`;
  updateRateButtons();
  $("rateVersions").innerHTML = state.rateVersions.map((v) => `
    <li>
      <strong>v${v.version}</strong> ${v.current ? '<span class="badge ok">newest</span>' : ""}
      ${v.source === "FILE" ? '<span class="muted small">the DMN file of the project (deployed when the app started)</span>'
        : `<span class="small">${v.restoredFrom ? `v${v.restoredFrom} deployed again` : "edited"} by ${escapeHtml(v.operator)} ${escapeHtml(ago(v.deployedAt))}${v.note ? `: ${escapeHtml(v.note)}` : ""}</span>`}
      ${v.changes.length ? `<ul class="small muted">${v.changes.map((c) => `<li>${escapeHtml(c)}</li>`).join("")}</ul>` : ""}
      ${v.current ? "" : `<button type="button" class="small-btn" data-rate-restore="${v.version}">Deploy again</button>`}
    </li>`).join("");
  $("rateVersions").querySelectorAll("[data-rate-restore]").forEach((b) => b.addEventListener("click", () => {
    const version = Number(b.dataset.rateRestore);
    if (!confirm(`Deploy the rates of version ${version} again, as version ${state.rates.version + 1}?`)) return;
    b.disabled = true;
    api(`/shipping/rates/versions/${version}/restore`, { method: "POST", body: { baseVersion: state.rates.version, note: $("rateNote").value.trim() || null } })
      .then((res) => { toast(`Rates of v${version} deployed as v${res.version}`); $("rateNote").value = ""; setTimeout(loadRates, 1500); state.rates = res; state.ratesDirty = false; renderRates(); })
      .catch((e) => { toast(e.message, true); b.disabled = false; loadRates(); });
  }));
}

/** The rows whose values differ from the newest version. */
function rateChanges() {
  const byId = Object.fromEntries(state.rates.rules.map((r) => [r.ruleId, r]));
  const changes = [];
  $("rateRows").querySelectorAll("tr[data-rule]").forEach((tr) => {
    const rule = byId[tr.dataset.rule];
    const v = (n) => tr.querySelector(`[name=${n}]`).value.trim();
    const change = { ruleId: rule.ruleId, carrier: v("carrier"), service: v("service"), cost: Number(v("cost")), days: Number(v("days")) };
    const changed = change.carrier !== rule.carrier || change.service !== rule.service || change.cost !== rule.cost || change.days !== rule.days;
    tr.classList.toggle("changed", changed);
    if (changed) changes.push(change);
  });
  return changes;
}

function updateRateButtons() {
  const n = state.rates ? rateChanges().length : 0;
  state.ratesDirty = n > 0;
  $("rateDeploy").disabled = n === 0;
  $("rateReset").disabled = n === 0;
}

// ---------- Ops: job workers (Camunda job search) ----------

const JOB_HEALTH = { INCIDENTS: ["Incidents", "bad"], RETRYING: ["Retrying", "warn"], WAITING: ["Not picked up", "warn"], OK: ["OK", "ok"], IDLE: ["Not run yet", "info"] };
const JOB_KIND = { TASK: "", TASK_LISTENER: "task listener", EXECUTION_LISTENER: "execution listener" };
const count = new Intl.NumberFormat("en");

function loadJobs() {
  return api("/ops/jobs").then((o) => { state.jobs = o; renderJobs(); })
    .catch((e) => { $("jobEmpty").hidden = false; $("jobEmpty").innerHTML = `<p>${escapeHtml(e.message)}</p>`; });
}

function renderJobs() {
  const o = state.jobs;
  $("jobEmpty").hidden = o.types.length > 0;
  $("jobSummary").innerHTML = `${o.types.length} job types · <strong>${count.format(o.inProgress)}</strong> being worked on · `
    + `<span class="${o.retrying ? "warn-text" : ""}">${count.format(o.retrying)} retrying</span> · `
    + `<span class="${o.incidents ? "bad-text" : ""}">${count.format(o.incidents)} out of retries</span> · `
    + `${count.format(o.errorsThrown)} BPMN errors · ${count.format(o.completed)} done`
    + (o.truncated ? ' <span class="muted">(counts of open jobs and errors stop at 1000)</span>' : "");
  $("jobRows").innerHTML = o.types.map((t) => {
    const [label, tone] = JOB_HEALTH[t.health] || [t.health, "info"];
    const open = state.jobOpen === t.type;
    return `
    <tr class="job-row${open ? " open" : ""}" data-job-type="${escapeHtml(t.type)}" tabindex="0" aria-expanded="${open}">
      <td><code>${escapeHtml(t.type)}</code>${t.connector ? ' <span class="badge info">connector</span>' : ""}${JOB_KIND[t.kind] ? `<div class="muted small">${JOB_KIND[t.kind]}</div>` : ""}</td>
      <td class="small">${escapeHtml(t.processes.join(", ") || "–")}</td>
      <td><span class="badge ${tone}">${label}</span></td>
      <td class="num">${t.inProgress || ""}${t.waiting ? `<span class="muted small"> +${t.waiting} waiting</span>` : ""}</td>
      <td class="num ${t.retrying ? "warn-text" : ""}">${t.retrying || ""}</td>
      <td class="num ${t.outOfRetries ? "bad-text" : ""}">${t.outOfRetries || ""}</td>
      <td class="num">${t.errorsThrown ? `${count.format(t.errorsThrown)}${t.topErrorCode ? `<div class="muted small">${escapeHtml(t.topErrorCode)}</div>` : ""}` : ""}</td>
      <td class="num">${count.format(t.completed)}${t.completedMore ? "+" : ""}</td>
      <td class="small">${t.lastCompletedAt ? `${escapeHtml(ago(t.lastCompletedAt))}<div class="muted">${escapeHtml(t.lastWorker || "")}</div>` : '<span class="muted">–</span>'}</td>
    </tr>${open ? `<tr class="job-detail"><td colspan="9" id="jobDetail"><p class="muted small">Loading…</p></td></tr>` : ""}`;
  }).join("");
  $("jobRows").querySelectorAll("[data-job-type]").forEach((r) => {
    const toggle = () => { state.jobOpen = state.jobOpen === r.dataset.jobType ? null : r.dataset.jobType; renderJobs(); };
    r.addEventListener("click", toggle);
    r.addEventListener("keydown", (e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); toggle(); } });
  });
  if (state.jobOpen) loadJobDetail(state.jobOpen);
  $("jobFailures").innerHTML = o.outOfRetries.length ? `
    <h4 class="small">Jobs out of retries <span class="muted">(each is an open incident; repair the order to go on)</span></h4>
    <ul class="stock-lines">${o.outOfRetries.slice(0, 10).map((f) => `
      <li><code>${escapeHtml(f.type)}</code> ${f.elementId ? `at ${escapeHtml(f.elementId)} ` : ""}(${escapeHtml(f.processId)})
        ${f.orderId ? `<button type="button" class="link order-id" data-job-order="${escapeHtml(f.orderId)}">${escapeHtml(f.orderId)}</button>` : `<span class="muted">instance ${escapeHtml(f.processInstanceKey)}</span>`}
        <span class="bad-text small">${escapeHtml(f.errorMessage || "")}</span></li>`).join("")}</ul>
    ${o.incidents > 10 ? `<p class="muted small">and ${o.incidents - 10} more</p>` : ""}` : "";
  $("jobFailures").querySelectorAll("[data-job-order]").forEach((b) => b.addEventListener("click", () => { showView("orders"); select(b.dataset.jobOrder); }));
}

const JOB_STATE = { COMPLETED: ["done", "ok"], CREATED: ["open", "info"], FAILED: ["failed", "bad"], ERROR_THROWN: ["BPMN error", "warn"], RETRIES_UPDATED: ["retries given", "info"], TIMED_OUT: ["timed out", "warn"], CANCELED: ["cancelled", "info"], MIGRATED: ["migrated", "info"] };

function loadJobDetail(type) {
  api(`/ops/jobs/${encodeURIComponent(type)}?limit=15`).then((d) => {
    const cell = $("jobDetail");
    if (!cell || state.jobOpen !== type) return;
    cell.innerHTML = d.jobs.length === 0 ? '<p class="muted small">No jobs of this type yet.</p>' : `
      <table class="inner">
        <thead><tr><th>Job</th><th>State</th><th>Where</th><th>Order</th><th>Worker</th><th class="num">Retries</th><th>Ended</th><th>Error</th></tr></thead>
        <tbody>${d.jobs.map((j) => {
          const [label, tone] = JOB_STATE[j.state] || [j.state.toLowerCase(), "info"];
          return `<tr>
            <td class="small">${escapeHtml(j.jobKey)}</td>
            <td><span class="badge ${tone}">${escapeHtml(label)}</span></td>
            <td class="small">${escapeHtml(j.elementId || "")}<div class="muted">${escapeHtml(j.processId)}</div></td>
            <td>${j.orderId ? `<button type="button" class="link order-id" data-job-order="${escapeHtml(j.orderId)}">${escapeHtml(j.orderId)}</button>` : '<span class="muted small">–</span>'}</td>
            <td class="small">${escapeHtml(j.worker || "–")}</td>
            <td class="num">${escapeHtml(j.retries ?? "")}</td>
            <td class="small">${j.endTime ? escapeHtml(ago(j.endTime)) : "–"}</td>
            <td class="small ${j.state === "FAILED" ? "bad-text" : ""}">${escapeHtml([j.errorCode, j.errorMessage].filter(Boolean).join(": ") || "")}</td>
          </tr>`;
        }).join("")}</tbody>
      </table>`;
    cell.querySelectorAll("[data-job-order]").forEach((b) => b.addEventListener("click", (e) => { e.stopPropagation(); showView("orders"); select(b.dataset.jobOrder); }));
  }).catch((e) => { const cell = $("jobDetail"); if (cell) cell.innerHTML = `<p class="bad-text small">${escapeHtml(e.message)}</p>`; });
}

// ---------- Task inbox (user tasks of all processes) ----------

const TASK_PRIORITIES = [[25, "Low"], [50, "Normal"], [75, "High"], [90, "Urgent"]];
const SUBJECT_LABEL = { ORDER: "Order", RETURN: "Return", CASE: "Case", STOCK_COUNT: "Stock count" };

function taskMe() {
  return ($("taskMe").value || "").trim();
}

function loadTasks() {
  const view = state.taskView || "ALL";
  const me = taskMe();
  if (view === "MINE" && !me) {
    state.tasks = { tasks: [], open: 0, unassigned: 0, overdue: 0 };
    renderTasks();
    return Promise.resolve();
  }
  const params = new URLSearchParams({ view, limit: "100" });
  if (me) params.set("me", me);
  if ($("taskGroup").value) params.set("group", $("taskGroup").value);
  return api(`/tasks?${params}`)
    .then((inbox) => { if (view === (state.taskView || "ALL")) { state.tasks = inbox; renderTasks(); } })
    .catch((e) => { $("taskEmpty").hidden = false; $("taskEmpty").innerHTML = `<p>${escapeHtml(e.message)}</p>`; });
}

function renderTasks() {
  const inbox = state.tasks || { tasks: [] };
  const view = state.taskView || "ALL";
  const me = taskMe();
  document.querySelectorAll("[data-task-view]").forEach((c) => {
    c.classList.toggle("active", c.dataset.taskView === view);
    const base = { ALL: "All", UNASSIGNED: "Unassigned", MINE: "Mine", OVERDUE: "Overdue" }[c.dataset.taskView];
    const n = { ALL: inbox.open, UNASSIGNED: inbox.unassigned, OVERDUE: inbox.overdue }[c.dataset.taskView];
    c.textContent = n != null ? `${base} (${n})` : base;
  });
  $("taskEmpty").hidden = inbox.tasks.length > 0;
  $("taskEmpty").innerHTML = `<p>${view === "MINE" && !me ? "Enter your name above to see your tasks." : "No open tasks here."}</p>`;
  $("taskRows").innerHTML = inbox.tasks.map((t) => {
    const mine = me && t.assignee && t.assignee.toLowerCase() === me.toLowerCase();
    const prio = TASK_PRIORITIES.some(([v]) => v === t.priority) ? TASK_PRIORITIES : [...TASK_PRIORITIES, [t.priority, String(t.priority)]].sort((a, b) => a[0] - b[0]);
    return `
    <tr class="${t.overdue ? "overdue" : ""}">
      <td class="num"><select data-task-priority="${t.userTaskKey}" aria-label="Priority">${prio.map(([v, l]) =>
        `<option value="${v}" ${v === t.priority ? "selected" : ""}>${escapeHtml(l)} (${v})</option>`).join("")}</select></td>
      <td>${escapeHtml(t.name)}<div class="muted small">${escapeHtml(t.processId)}</div></td>
      <td>${t.subject ? `<button type="button" class="link order-id" data-task-open="${escapeHtml(t.subject.type)}:${escapeHtml(t.subject.id)}">${escapeHtml(SUBJECT_LABEL[t.subject.type])} ${escapeHtml(t.subject.id)}</button>` : '<span class="muted">–</span>'}</td>
      <td>${escapeHtml(t.candidateGroups.join(", ") || "–")}</td>
      <td>${t.assignee ? `<span class="badge ${mine ? "ok" : "info"}">${escapeHtml(t.assignee)}</span>` : '<span class="muted">nobody</span>'}</td>
      <td>${t.dueDate ? `<span class="${t.overdue ? "bad-text" : ""}">${escapeHtml(dateTime.format(new Date(t.dueDate)))}</span>` : '<span class="muted">–</span>'}</td>
      <td>${escapeHtml(ago(t.createdAt))}</td>
      <td><div class="row-actions">
        ${mine ? `<button type="button" data-task-unassign="${t.userTaskKey}">Unassign</button>`
          : `<button type="button" data-task-claim="${t.userTaskKey}" ${me ? "" : 'disabled title="Enter your name above"'}>${t.assignee ? "Take over" : "Claim"}</button>`}
        <button type="button" data-task-assign="${t.userTaskKey}">Assign…</button>
        <button type="button" data-task-postpone="${t.userTaskKey}" title="Moves the due date one day later">+1 day</button>
      </div></td>
    </tr>`;
  }).join("");
  $("taskNote").textContent = inbox.open > inbox.tasks.length && view === "ALL"
    ? `Showing the ${inbox.tasks.length} most urgent of ${inbox.open} open tasks.` : "";
  const byKey = Object.fromEntries(inbox.tasks.map((t) => [t.userTaskKey, t]));
  $("taskRows").querySelectorAll("[data-task-claim]").forEach((b) => b.addEventListener("click", () => {
    const t = byKey[b.dataset.taskClaim];
    if (t.assignee && !confirm(`${t.name} is assigned to ${t.assignee}. Take it over?`)) return;
    taskAction(b, () => api(`/tasks/${t.userTaskKey}/assignment`, { method: "POST", body: { assignee: taskMe(), override: !!t.assignee } }),
      `${t.name}: assigned to you`);
  }));
  $("taskRows").querySelectorAll("[data-task-unassign]").forEach((b) => b.addEventListener("click", () =>
    taskAction(b, () => api(`/tasks/${b.dataset.taskUnassign}/assignment`, { method: "DELETE" }), "Task unassigned")));
  $("taskRows").querySelectorAll("[data-task-assign]").forEach((b) => b.addEventListener("click", () => {
    const t = byKey[b.dataset.taskAssign];
    const who = (prompt(`Assign "${t.name}" to:`, t.assignee || "") || "").trim();
    if (!who) return;
    taskAction(b, () => api(`/tasks/${t.userTaskKey}/assignment`, { method: "POST", body: { assignee: who, override: true } }),
      `${t.name}: assigned to ${who}`);
  }));
  $("taskRows").querySelectorAll("[data-task-postpone]").forEach((b) => b.addEventListener("click", () => {
    const t = byKey[b.dataset.taskPostpone];
    const from = t.dueDate && new Date(t.dueDate) > new Date() ? new Date(t.dueDate) : new Date();
    const due = new Date(from.getTime() + 24 * 3600 * 1000).toISOString();
    taskAction(b, () => api(`/tasks/${t.userTaskKey}`, { method: "PATCH", body: { dueDate: due } }), `${t.name}: due ${dateTime.format(new Date(due))}`);
  }));
  $("taskRows").querySelectorAll("[data-task-priority]").forEach((s) => s.addEventListener("change", () =>
    taskAction(s, () => api(`/tasks/${s.dataset.taskPriority}`, { method: "PATCH", body: { priority: Number(s.value) } }), "Priority changed")));
  $("taskRows").querySelectorAll("[data-task-open]").forEach((b) => b.addEventListener("click", () => {
    const [type, id] = b.dataset.taskOpen.split(":");
    if (type === "ORDER") { showView("orders"); select(id); }
    else if (type === "RETURN") selectReturn(id);
    else if (type === "STOCK_COUNT") { showView("inventory"); document.querySelector(".stock-counts").scrollIntoView(); }
    else selectCase(id);
  }));
}

/** Runs a task command, then reloads (twice: Camunda's search data catches up a moment later). */
function taskAction(control, call, message) {
  control.disabled = true;
  call()
    .then(() => { toast(message); setTimeout(loadTasks, 800); setTimeout(loadTasks, 2500); })
    .catch((e) => { toast(e.message, true); loadTasks(); })
    .finally(() => { control.disabled = false; });
}

// ---------- Ops: bulk actions (Camunda batch operations) ----------

const BULK_LABEL = { RETRY_INCIDENTS: "Retry incidents", MOVE_TO_LATEST: "Move to newest version" };
const BATCH_STATE = {
  PENDING: { label: "Starting", tone: "info" }, CREATED: { label: "Created", tone: "info" },
  ACTIVE: { label: "Running", tone: "info" }, SUSPENDED: { label: "Suspended", tone: "warn" },
  COMPLETED: { label: "Completed", tone: "ok" }, PARTIALLY_COMPLETED: { label: "Partly completed", tone: "warn" },
  FAILED: { label: "Failed", tone: "bad" }, CANCELED: { label: "Cancelled", tone: "" },
};
const ITEM_STATE = {
  PENDING: { label: "Waiting", tone: "info" }, ACTIVE: { label: "Running", tone: "info" },
  COMPLETED: { label: "Done", tone: "ok" }, FAILED: { label: "Failed", tone: "bad" },
  SKIPPED: { label: "Skipped", tone: "warn" }, CANCELED: { label: "Cancelled", tone: "" },
};
const BATCH_RUNNING = new Set(["PENDING", "CREATED", "ACTIVE"]);
let bulkTimer = null;

function loadBulk() {
  const kind = state.bulkKind || "INCIDENT";
  return Promise.all([api(`/ops/bulk/candidates?kind=${kind}&limit=30`), api("/ops/bulk?limit=8")])
    .then(([candidates, batches]) => {
      if (kind !== (state.bulkKind || "INCIDENT")) return;
      state.bulkCandidates = candidates;
      state.bulkBatches = batches;
      const shown = new Set(candidates.map((c) => c.orderId));
      state.bulkSelected = new Set([...(state.bulkSelected || [])].filter((id) => shown.has(id)));
      renderBulk();
      scheduleBatchPoll();
    })
    .catch((e) => { $("bulkEmpty").hidden = false; $("bulkEmpty").innerHTML = `<p>${escapeHtml(e.message)}</p>`; });
}

/** While a batch is still running, follow it every 2 seconds (only the batch list). */
function scheduleBatchPoll() {
  clearTimeout(bulkTimer);
  if (!(state.bulkBatches || []).some((b) => BATCH_RUNNING.has(b.state))) return;
  bulkTimer = setTimeout(() => {
    if (state.view !== "ops" || document.hidden) return;
    api("/ops/bulk?limit=8").then((batches) => { state.bulkBatches = batches; renderBatches(); scheduleBatchPoll(); })
      .catch(() => {});
  }, 2000);
}

function renderBulk() {
  const kind = state.bulkKind || "INCIDENT";
  const list = state.bulkCandidates || [];
  const sel = state.bulkSelected || new Set();
  document.querySelectorAll("[data-bulk-kind]").forEach((c) => c.classList.toggle("active", c.dataset.bulkKind === kind));
  $("bulkEmpty").hidden = list.length > 0;
  $("bulkEmpty").innerHTML = `<p>${kind === "INCIDENT" ? "No running order has an open incident." : "Every running order is on the newest version."}</p>`;
  $("bulkRows").innerHTML = list.map((c) => `
    <tr>
      <td class="pick"><input type="checkbox" data-bulk-order="${escapeHtml(c.orderId)}" aria-label="Select ${escapeHtml(c.orderId)}" ${sel.has(c.orderId) ? "checked" : ""}></td>
      <td><button type="button" class="link order-id" data-open-order="${escapeHtml(c.orderId)}">${escapeHtml(c.orderId)}</button></td>
      <td>${c.status ? badge(c.status) : ""}</td>
      <td>v${escapeHtml(c.version)}${c.outdated ? ` <span class="muted">(newest v${escapeHtml(c.latestVersion)})</span>` : ' <span class="version-latest">newest</span>'}</td>
      <td>${c.incident ? `<span class="badge bad">in ${escapeHtml(c.incidentIn)}</span>` : '<span class="muted">–</span>'}</td>
    </tr>`).join("");
  $("bulkRows").querySelectorAll("[data-bulk-order]").forEach((box) => box.addEventListener("change", () => {
    if (box.checked) sel.add(box.dataset.bulkOrder); else sel.delete(box.dataset.bulkOrder);
    state.bulkSelected = sel;
    updateBulkButtons();
  }));
  $("bulkRows").querySelectorAll("[data-open-order]").forEach((b) => b.addEventListener("click", () => {
    showView("orders"); select(b.dataset.openOrder);
  }));
  updateBulkButtons();
  renderBatches();
}

function updateBulkButtons() {
  const n = (state.bulkSelected || new Set()).size;
  const list = state.bulkCandidates || [];
  $("bulkAll").checked = list.length > 0 && n === list.length;
  $("bulkAll").indeterminate = n > 0 && n < list.length;
  $("bulkRetry").disabled = n === 0;
  $("bulkMove").disabled = n === 0;
  $("bulkRetry").textContent = `Retry incidents${n ? ` (${n})` : ""}`;
  $("bulkMove").textContent = `Move to newest version${n ? ` (${n})` : ""}`;
}

function renderBatches() {
  const batches = state.bulkBatches || [];
  $("bulkBatches").innerHTML = batches.map((b) => {
    const done = b.completed + b.failed + b.items.filter((i) => i.state === "SKIPPED" || i.state === "CANCELED").length;
    return `
    <li>
      <div class="bulk-head">
        <strong>${escapeHtml(BULK_LABEL[b.action] || b.action)}</strong>
        <span class="muted small">${escapeHtml(b.label)} · batch ${escapeHtml(b.batchOperationKey)} · ${escapeHtml(ago(b.createdAt))} by ${escapeHtml(b.operator)}</span>
        ${badge(b.state, BATCH_STATE)}
      </div>
      <div class="bulk-progress">
        <progress max="${escapeHtml(b.total)}" value="${escapeHtml(done)}"></progress>
        <span class="small">${escapeHtml(b.completed)} done${b.failed ? `, <span class="bad-text">${escapeHtml(b.failed)} failed</span>` : ""} of ${escapeHtml(b.total)}</span>
      </div>
      <details${b.failed ? " open" : ""}>
        <summary class="small">Instances</summary>
        <ul class="bulk-items">${b.items.map((i) => `
          <li>${badge(i.state, ITEM_STATE)} <span class="order-id">${escapeHtml(i.orderId)}</span>
            <span class="muted small">${escapeHtml(i.processId || "")} ${escapeHtml(i.processInstanceKey)}</span>
            ${i.error ? `<div class="small bad-text">${escapeHtml(i.error)}</div>` : ""}</li>`).join("")}
        </ul>
      </details>
    </li>`;
  }).join("") || `<li class="muted small">No bulk actions yet.</li>`;
}

function runBulk(action) {
  const ids = [...(state.bulkSelected || [])];
  if (!ids.length) return;
  const what = action === "RETRY_INCIDENTS"
    ? "Retry the incidents of" : "Move to the newest version";
  if (!confirm(`${what} ${ids.length} order${ids.length === 1 ? "" : "s"}? Camunda runs it as a batch operation on exactly these orders' instances.` +
    (action === "RETRY_INCIDENTS" ? " A simulated shipping outage is switched off first." : ""))) return;
  const button = action === "RETRY_INCIDENTS" ? $("bulkRetry") : $("bulkMove");
  button.disabled = true;
  api("/ops/bulk", { method: "POST", body: { action, orderIds: ids } })
    .then((res) => {
      state.bulkResult = res;
      state.bulkSelected = new Set();
      const started = res.batches.reduce((n, b) => n + b.total, 0);
      toast(res.batches.length
        ? `${BULK_LABEL[action]}: ${res.batches.length} batch${res.batches.length === 1 ? "" : "es"} for ${started} instance${started === 1 ? "" : "s"}` +
          (res.skipped.length ? `, ${res.skipped.length} order${res.skipped.length === 1 ? "" : "s"} skipped` : "")
        : `Nothing to do: ${res.skipped.length} order${res.skipped.length === 1 ? "" : "s"} skipped`, res.batches.length === 0);
      renderBulkResult();
      loadBulk();
      setTimeout(loadOps, 3000);
    })
    .catch((e) => { toast(e.message, true); updateBulkButtons(); });
}

function renderBulkResult() {
  const res = state.bulkResult;
  $("bulkResult").hidden = !res || res.skipped.length === 0;
  if ($("bulkResult").hidden) return;
  const groups = {};
  res.skipped.forEach((s) => { (groups[s.reason] = groups[s.reason] || []).push(s.orderId); });
  $("bulkResult").innerHTML = `<strong>Skipped</strong><ul>${Object.entries(groups).map(([reason, ids]) => `
    <li><strong>${ids.length} ×</strong> ${escapeHtml(reason)} <span class="muted">(${escapeHtml(ids.slice(0, 4).join(", "))}${ids.length > 4 ? ", …" : ""})</span></li>`).join("")}</ul>`;
}

function renderOps() {
  $("opsLoading").hidden = !!state.ops;
  $("opsRows").innerHTML = (state.ops || []).map((p) => p.versions.map((v, i) => {
    const latest = v.version === p.latestVersion;
    return `
    <tr>
      <td>${i === 0 ? `<span class="order-id">${escapeHtml(p.processId)}</span>` : ""}</td>
      <td>v${escapeHtml(v.version)}${latest ? ' <span class="version-latest">newest</span>' : ""}</td>
      <td class="num">${escapeHtml(v.running)}</td>
      <td><div class="row-actions"><button type="button" class="link" data-changes="${escapeHtml(p.processId)}" data-version="${escapeHtml(v.version)}" data-latest="${latest ? "1" : ""}"
             title="${latest ? "What changed since the version before" : `What changed from v${escapeHtml(v.version)} to v${escapeHtml(p.latestVersion)}`}">What changed</button>${!latest && v.running > 0
        ? `<button type="button" data-migrate="${escapeHtml(p.processId)}" data-version="${escapeHtml(v.version)}"
             title="Moves up to ${MIGRATION_BATCH} running instances to v${escapeHtml(p.latestVersion)}">Move to v${escapeHtml(p.latestVersion)}</button>` : ""}</div></td>
    </tr>`;
  }).join("")).join("");

  const res = state.opsResult;
  $("opsResult").hidden = !res;
  if (res) {
    const groups = {};
    res.refused.forEach((x) => { (groups[x.reason] = groups[x.reason] || []).push(x.orderId || x.processInstanceKey); });
    $("opsResult").innerHTML = `
      <h3>${escapeHtml(res.processId)} v${escapeHtml(res.fromVersion)} → v${escapeHtml(res.toVersion)}</h3>
      <p>${escapeHtml(res.moved)} moved, ${escapeHtml(res.refused.length)} refused. ${escapeHtml(res.stillRunning)} still running on v${escapeHtml(res.fromVersion)}.</p>
      ${Object.keys(groups).length ? `<ul>${Object.entries(groups).map(([reason, ids]) => `
        <li><strong>${ids.length} ×</strong> ${escapeHtml(reason)} <span class="muted">(${escapeHtml(ids.slice(0, 3).join(", "))}${ids.length > 3 ? ", …" : ""})</span></li>`).join("")}</ul>` : ""}`;
  }
  $("opsLog").innerHTML = state.opsLog.length ? repairLogHtml(state.opsLog, true) : `<li class="muted">Nothing yet</li>`;
}

function migrateVersion(button, processId, version) {
  const p = (state.ops || []).find((x) => x.processId === processId);
  if (!confirm(`Move up to ${MIGRATION_BATCH} running instances of ${processId} v${version} to v${p ? p.latestVersion : "?"}? Instances Camunda can't map stay where they are.`)) return;
  const original = button.textContent;
  button.disabled = true;
  button.textContent = "Moving…";
  api("/ops/migrations", { method: "POST", body: { processId, fromVersion: Number(version), limit: MIGRATION_BATCH } })
    .then((res) => {
      state.opsResult = res;
      toast(`${processId} v${version}: ${res.moved} moved, ${res.refused.length} refused`, res.moved === 0 && res.refused.length > 0);
      loadOps();
    })
    .catch((e) => toast(e.message, true))
    .finally(() => { button.disabled = false; button.textContent = original; });
}

// ---------- Ops: what changed between two versions ----------

const typeLabel = (t) => (t || "").replace(/([A-Z])/g, " $1").toLowerCase();

function loadChanges(processId, from, to) {
  const params = new URLSearchParams();
  if (from) params.set("from", from);
  if (to) params.set("to", to);
  $("opsChanges").hidden = false;
  $("opsChanges").innerHTML = '<p class="muted small">Comparing…</p>';
  api(`/ops/processes/${encodeURIComponent(processId)}/changes?${params}`).then(renderChanges)
    .catch((e) => { $("opsChanges").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function changeField(f) {
  return `<tr><th>${escapeHtml(f.field)}</th><td class="change-before">${f.before == null ? '<span class="muted">—</span>' : escapeHtml(f.before)}</td><td class="change-after">${f.after == null ? '<span class="muted">—</span>' : escapeHtml(f.after)}</td></tr>`;
}

function elementLine(e, withActive) {
  return `<li><span class="badge info">${escapeHtml(typeLabel(e.type))}</span> ${e.name ? escapeHtml(e.name) : `<code>${escapeHtml(e.elementId)}</code>`}${e.name ? ` <span class="muted small"><code>${escapeHtml(e.elementId)}</code></span>` : ""}${e.parent ? ` <span class="muted small">inside ${escapeHtml(e.parent)}</span>` : ""}${withActive && e.active ? ` <span class="badge warn">${count.format(e.active)} waiting here</span>` : ""}</li>`;
}

function renderChanges(c) {
  const options = (selected) => c.versions.map((v) => `<option value="${v}"${v === selected ? " selected" : ""}>v${v}</option>`).join("");
  const im = c.impact;
  let summary;
  if (c.identical) {
    summary = `<div class="callout info small">The two versions have the very same BPMN. Camunda deployed it again because another file of the same deployment changed: it gives every resource of a deployment a new version. Instances move between them without any difference.</div>`;
  } else if (!c.behaviourChanged) {
    summary = `<div class="callout info small">No element, setting or flow changed: only the diagram layout or documentation differs.</div>`;
  } else {
    summary = "";
  }
  const impact = im.running === 0
    ? `<p class="small muted">No instance is running on v${c.from.version}.</p>`
    : im.blocked.length
      ? `<div class="callout warn small"><strong>${count.format(im.running)} instance${im.running === 1 ? "" : "s"} running on v${c.from.version}.</strong> Some wait at elements migration by id can't map; Camunda refuses to move those:<ul>${im.blocked.map((b) => `<li><strong>${count.format(b.active)}</strong> at ${escapeHtml(b.name || b.elementId)} <span class="muted">(${escapeHtml(b.elementId)})</span>: ${escapeHtml(b.reason)}</li>`).join("")}</ul></div>`
      : `<div class="callout ok small"><strong>${count.format(im.running)} instance${im.running === 1 ? "" : "s"} running on v${c.from.version}.</strong> Every element they wait at is in v${c.to.version} with the same type, so moving them by element id can map them${im.activeAtChanged ? `; ${count.format(im.activeAtChanged)} wait at elements whose settings changed and go on with the new settings` : ""}.</div>`;
  const section = (title, list, html) => list.length ? `<h4 class="small">${title} <span class="muted">${list.length}</span></h4>${html}` : "";
  $("opsChanges").innerHTML = `
    <div class="changes-head">
      <h3>${escapeHtml(c.processId)}: what changed</h3>
      <label class="inline-label">from <select id="chFrom">${options(c.from.version)}</select></label>
      <label class="inline-label">to <select id="chTo">${options(c.to.version)}</select></label>
      <button type="button" class="link" id="chClose">Close</button>
    </div>
    ${summary}
    ${impact}
    ${c.behaviourChanged ? `<p class="small muted">${count.format(c.unchanged)} elements unchanged.</p>` : ""}
    ${section("Added", c.added, `<ul class="changes-list">${c.added.map((e) => elementLine(e, false)).join("")}</ul>`)}
    ${section("Removed", c.removed, `<ul class="changes-list">${c.removed.map((e) => elementLine(e, true)).join("")}</ul>`)}
    ${section("Changed", c.changed, c.changed.map((e) => `
      <div class="change-el">${elementLine(e, true).replace(/^<li>|<\/li>$/g, "")}
        <table class="small change-fields"><thead><tr><th></th><th>v${c.from.version}</th><th>v${c.to.version}</th></tr></thead><tbody>${e.fields.map(changeField).join("")}</tbody></table>
      </div>`).join(""))}
    ${section("Sequence flows", [...c.flowsAdded, ...c.flowsRemoved, ...c.flowsChanged], `<ul class="changes-list small">
      ${c.flowsAdded.map((f) => `<li><span class="badge ok">new</span> ${escapeHtml(f.from)} → ${escapeHtml(f.to)}${f.fields.length ? ` <span class="muted">when <code>${escapeHtml(f.fields[0].after)}</code></span>` : ""}</li>`).join("")}
      ${c.flowsRemoved.map((f) => `<li><span class="badge bad">gone</span> ${escapeHtml(f.from)} → ${escapeHtml(f.to)}</li>`).join("")}
      ${c.flowsChanged.map((f) => `<li><span class="badge warn">changed</span> ${escapeHtml(f.from)} → ${escapeHtml(f.to)}: ${f.fields.map((x) => `${escapeHtml(x.field)} <span class="change-before">${escapeHtml(x.before || "—")}</span> → <span class="change-after">${escapeHtml(x.after || "—")}</span>`).join(", ")}</li>`).join("")}
    </ul>`)}`;
  const recompare = () => loadChanges(c.processId, $("chFrom").value, $("chTo").value);
  $("chFrom").addEventListener("change", recompare);
  $("chTo").addEventListener("change", recompare);
  $("chClose").addEventListener("click", () => { $("opsChanges").hidden = true; });
}

// ---------- Heatmap: where a process's instances are, drawn on its BPMN diagram ----------

const BPMN_NS = "http://www.omg.org/spec/BPMN/20100524/MODEL";
const BPMNDI_NS = "http://www.omg.org/spec/BPMN/20100524/DI";
const DC_NS = "http://www.omg.org/spec/DD/20100524/DC";
const DI_NS = "http://www.omg.org/spec/DD/20100524/DI";
const HEAT_REFRESH_MS = 15000;
const HEAT_WINDOW_LABEL = { RUNNING: "running now", DAY: "started in the last 24 hours", ALL: "all time" };

function loadHeatmap(withDiagram) {
  loadThroughput();
  loadCycleTimes();
  loadHandbook();
  const processId = state.hmProcess;
  const diagram = withDiagram || !state.hmDiagram || state.hmDiagram.processId !== processId
    ? fetch(new URL(`/ops/heatmap/${encodeURIComponent(processId)}/diagram`, location.origin),
      { headers: { Accept: "application/xml" } })
      .then((r) => { if (!r.ok) throw new Error(`Diagram: HTTP ${r.status}`); return r.text(); })
      .then((xml) => ({ processId, model: parseBpmn(xml) }))
    : Promise.resolve(state.hmDiagram);
  return Promise.all([api(`/ops/heatmap/${encodeURIComponent(processId)}?window=${state.hmWindow}`), diagram])
    .then(([heat, d]) => {
      if (processId !== state.hmProcess) return;
      state.heat = heat;
      state.hmDiagram = d;
      renderHeatmap();
      if (state.hmStep) loadWaiting(state.hmStep);
    })
    .catch((e) => toast(e.message, true));
}

/** Shapes and edges from the BPMN diagram interchange (the positions the modeler saved). */
function parseBpmn(xml) {
  const doc = new DOMParser().parseFromString(xml, "application/xml");
  const elements = {};
  for (const el of doc.getElementsByTagNameNS(BPMN_NS, "*")) {
    const id = el.getAttribute("id");
    if (id) elements[id] = { type: el.localName, name: (el.getAttribute("name") || "").replace(/\s+/g, " ").trim(), el };
  }
  const bounds = (node) => {
    const b = node && node.getElementsByTagNameNS(DC_NS, "Bounds")[0];
    return b && { x: +b.getAttribute("x"), y: +b.getAttribute("y"), w: +b.getAttribute("width"), h: +b.getAttribute("height") };
  };
  const shapes = [];
  for (const s of doc.getElementsByTagNameNS(BPMNDI_NS, "BPMNShape")) {
    const id = s.getAttribute("bpmnElement");
    const e = elements[id];
    if (!e) continue;
    const label = s.getElementsByTagNameNS(BPMNDI_NS, "BPMNLabel")[0];
    shapes.push({ id, type: e.type, name: e.name, expanded: s.getAttribute("isExpanded") === "true",
      b: bounds(s), label: label ? bounds(label) : null,
      multi: !!e.el.getElementsByTagNameNS(BPMN_NS, "multiInstanceLoopCharacteristics")[0],
      sequential: (e.el.getElementsByTagNameNS(BPMN_NS, "multiInstanceLoopCharacteristics")[0] || { getAttribute: () => null })
        .getAttribute("isSequential") === "true" });
  }
  const edges = [];
  for (const edge of doc.getElementsByTagNameNS(BPMNDI_NS, "BPMNEdge")) {
    const points = [...edge.getElementsByTagNameNS(DI_NS, "waypoint")].map((p) => [+p.getAttribute("x"), +p.getAttribute("y")]);
    const e = elements[edge.getAttribute("bpmnElement")];
    if (points.length > 1) edges.push({ id: edge.getAttribute("bpmnElement"), points, kind: e ? e.type : "", name: e ? e.name : "" });
  }
  const xs = [], ys = [];
  shapes.forEach((s) => { xs.push(s.b.x, s.b.x + s.b.w); ys.push(s.b.y, s.b.y + s.b.h); });
  edges.forEach((e) => e.points.forEach(([x, y]) => { xs.push(x); ys.push(y); }));
  const pad = 30;
  const box = xs.length
    ? { x: Math.min(...xs) - pad, y: Math.min(...ys) - pad, w: Math.max(...xs) - Math.min(...xs) + 2 * pad, h: Math.max(...ys) - Math.min(...ys) + 2 * pad }
    : { x: 0, y: 0, w: 100, h: 100 };
  return { shapes, edges, box };
}

/** Breaks a step name into lines that fit its box. */
function wrapLabel(text, maxChars) {
  const lines = [];
  let line = "";
  for (const word of text.split(" ")) {
    if (line && (line + " " + word).length > maxChars) { lines.push(line); line = word; } else line = line ? line + " " + word : word;
  }
  if (line) lines.push(line);
  return lines.slice(0, 4);
}

function svgText(lines, cx, cy, cls) {
  const lh = 13;
  const top = cy - ((lines.length - 1) * lh) / 2;
  return `<text class="${cls}" x="${cx}" y="${top}" text-anchor="middle" dominant-baseline="middle">${lines
    .map((l, i) => `<tspan x="${cx}" y="${top + i * lh}">${escapeHtml(l)}</tspan>`).join("")}</text>`;
}

function heatLevel(here, max) {
  if (!here) return 0;
  return Math.max(1, Math.min(5, Math.ceil((5 * Math.log(1 + here)) / Math.log(1 + Math.max(max, 1)))));
}

/**
 * Draws the diagram. Heatmap: {@code stepsById} gives how many instances are at each step. Path of one
 * instance: {@code path} = { steps: { elementId: { cls, count, text, incident } }, flows: Set of flow ids taken }.
 */
function drawDiagram(model, stepsById, selected, path) {
  const max = Math.max(1, ...Object.values(stepsById).map((s) => s.here));
  const parts = [];
  const outsideLabels = []; // drawn last, so no neighbouring shape hides them
  const shape = (s) => {
    const { x, y, w, h } = s.b;
    const step = stepsById[s.id];
    const here = step ? step.here : 0;
    const incidents = step ? step.incidents : 0;
    const level = heatLevel(here, max);
    const p = path && path.steps[s.id];
    const cls = ["bpmn-shape", `heat-${level}`, incidents ? "has-incident" : "", s.id === selected ? "selected" : "",
      step ? "clickable" : "", path ? `path-${p ? p.cls : "none"}` : ""].filter(Boolean).join(" ");
    const title = path
      ? `<title>${escapeHtml(s.name || s.id)}: ${escapeHtml(p ? p.text : "not reached")}</title>`
      : `<title>${escapeHtml(s.name || s.id)}${here ? `: ${here} here` : ""}${incidents ? `, ${incidents} with an incident` : ""}</title>`;
    let body;
    const cx = x + w / 2, cy = y + h / 2;
    if (/Event$/.test(s.type)) {
      const r = Math.min(w, h) / 2;
      body = `<circle cx="${cx}" cy="${cy}" r="${r}" class="${s.type === "endEvent" ? "end" : ""}"/>` +
        (/intermediate|boundary/.test(s.type) ? `<circle cx="${cx}" cy="${cy}" r="${r - 3}" class="inner"/>` : "");
      const lb = s.label || { x: x - 30, y: y + h + 4, w: w + 60, h: 14 };
      if (s.name) outsideLabels.push(svgText(wrapLabel(s.name, Math.max(12, Math.round(lb.w / 6))), lb.x + lb.w / 2, lb.y + lb.h / 2, "bpmn-label outside"));
    } else if (/Gateway$/.test(s.type)) {
      body = `<polygon points="${cx},${y} ${x + w},${cy} ${cx},${y + h} ${x},${cy}"/>` +
        `<text class="bpmn-mark" x="${cx}" y="${cy + 1}" text-anchor="middle" dominant-baseline="middle">${
          { exclusiveGateway: "×", parallelGateway: "+", inclusiveGateway: "○", eventBasedGateway: "⬠" }[s.type] || ""}</text>`;
      const lb = s.label;
      if (s.name && lb) outsideLabels.push(svgText(wrapLabel(s.name, Math.max(12, Math.round(lb.w / 6))), lb.x + lb.w / 2, lb.y + lb.h / 2, "bpmn-label outside"));
    } else if (s.expanded) {
      body = `<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="10" class="container ${s.type === "adHocSubProcess" ? "adhoc" : ""}"/>` +
        `<text class="bpmn-label container-label" x="${x + 10}" y="${y + 16}">${escapeHtml(s.name || "")}</text>`;
    } else {
      body = `<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="8" class="${s.type === "callActivity" ? "call" : ""}"/>` +
        svgText(wrapLabel(s.name || s.id, Math.max(8, Math.round(w / 6.4))), cx, cy, "bpmn-label") +
        (s.multi ? `<text class="bpmn-mark small" x="${cx}" y="${y + h - 7}" text-anchor="middle">${s.sequential ? "≡" : "|||"}</text>` : "");
    }
    let badges = "";
    if (here) {
      const label = String(here);
      const bw = 10 + label.length * 7;
      badges += `<g class="heat-badge"><rect x="${x + w - bw + 6}" y="${y - 9}" width="${bw}" height="18" rx="9"/>` +
        `<text x="${x + w - bw / 2 + 6}" y="${y}" text-anchor="middle" dominant-baseline="middle">${label}</text></g>`;
    }
    if (incidents) {
      const label = String(incidents);
      const bw = 10 + label.length * 7;
      badges += `<g class="incident-badge"><rect x="${x + w - bw + 6}" y="${y + h - 9}" width="${bw}" height="18" rx="9"/>` +
        `<text x="${x + w - bw / 2 + 6}" y="${y + h}" text-anchor="middle" dominant-baseline="middle">${label}</text></g>`;
    }
    if (p && p.count > 1) {
      const label = `×${p.count}`;
      const bw = 10 + label.length * 7;
      badges += `<g class="path-badge"><rect x="${x + w - bw + 6}" y="${y - 9}" width="${bw}" height="18" rx="9"/>` +
        `<text x="${x + w - bw / 2 + 6}" y="${y}" text-anchor="middle" dominant-baseline="middle">${label}</text></g>`;
    }
    if (p && p.incident) {
      badges += `<g class="incident-badge"><rect x="${x + w - 12}" y="${y + h - 9}" width="18" height="18" rx="9"/>` +
        `<text x="${x + w - 3}" y="${y + h}" text-anchor="middle" dominant-baseline="middle">!</text></g>`;
    }
    return `<g class="${cls}" data-step="${escapeHtml(s.id)}">${title}${body}${badges}</g>`;
  };
  // Containers first, then the flows, then everything on top
  model.shapes.filter((s) => s.expanded).forEach((s) => parts.push(shape(s)));
  const mk = path ? "p-arrow" : "arrow";
  model.edges.forEach((e) => {
    const taken = path && path.flows.has(e.id);
    const cls = ["bpmn-flow", e.kind === "association" ? "assoc" : "", path && e.kind !== "association" ? (taken ? "taken" : "not-taken") : ""].join(" ");
    parts.push(`<polyline class="${cls}" points="${e.points.map((pt) => pt.join(",")).join(" ")}" marker-end="${e.kind === "association" ? "" : `url(#${mk}${taken ? "-taken" : ""})`}"/>`);
  });
  model.shapes.filter((s) => !s.expanded && !/Event$/.test(s.type)).forEach((s) => parts.push(shape(s)));
  model.shapes.filter((s) => /Event$/.test(s.type)).forEach((s) => parts.push(shape(s))); // boundary events sit on tasks
  parts.push(...outsideLabels);
  const { x, y, w, h } = model.box;
  const zoom = path ? (path.zoom ? 1 : null) : state.hmZoom;
  // Fit: natural size, shrunk by CSS (max-width) when wider than the page, never blown up
  const size = `width="${Math.round(w * (zoom || 1))}" height="${Math.round(h * (zoom || 1))}"`;
  return `<svg class="bpmn ${zoom ? "" : "fit"}" viewBox="${x} ${y} ${w} ${h}" ${size} xmlns="http://www.w3.org/2000/svg" role="img" aria-label="Process diagram">
    <defs><marker id="${mk}" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse"><path d="M0,0 L10,5 L0,10 z" class="arrowhead"/></marker>
      ${path ? `<marker id="${mk}-taken" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path d="M0,0 L10,5 L0,10 z" class="arrowhead taken"/></marker>` : ""}</defs>
    ${parts.join("")}</svg>`;
}

function renderHeatmap() {
  const heat = state.heat;
  if (!heat || !state.hmDiagram) return;
  const byId = {};
  heat.steps.forEach((s) => { byId[s.elementId] = s; });
  $("hmSummary").textContent = `${heat.instances} instance${heat.instances === 1 ? "" : "s"} ${HEAT_WINDOW_LABEL[heat.window]}` +
    (heat.withIncident ? `, ${heat.withIncident} of them with an open incident` : "") +
    ` · versions counted: ${heat.versions.length ? heat.versions.map((v) => "v" + v).join(", ") : "none"} · drawn: v${heat.latestVersion}`;
  $("hmDiagram").innerHTML = drawDiagram(state.hmDiagram.model, byId, state.hmStep);
  $("hmZoomLabel").textContent = state.hmZoom ? `${Math.round(state.hmZoom * 100)}%` : "Fit";

  const rows = heat.steps.filter((s) => s.here > 0 || (heat.window !== "RUNNING" && (s.completed || s.canceled)))
    .filter((s) => s.here > 0 || /Task$|callActivity|subProcess|adHocSubProcess/.test(s.type || "task"))
    .sort((a, b) => b.here - a.here || b.incidents - a.incidents || b.completed - a.completed);
  $("hmRows").innerHTML = rows.map((s) => `
    <tr class="clickable ${s.elementId === state.hmStep ? "selected" : ""}" data-step="${escapeHtml(s.elementId)}">
      <td>${escapeHtml(s.name || s.elementId)}${s.onLatest ? "" : ' <span class="muted small">(older versions only)</span>'}</td>
      <td class="num">${s.here ? `<strong>${escapeHtml(s.here)}</strong>` : "0"}</td>
      <td class="num">${s.incidents ? `<span class="bad-text">${escapeHtml(s.incidents)}</span>` : "0"}</td>
      <td>${s.oldestSince ? `<span title="${escapeHtml(dateTime.format(new Date(s.oldestSince)))}">${escapeHtml(ago(s.oldestSince))}</span>` : ""}</td>
      <td class="num">${escapeHtml(s.completed)}</td>
      <td class="num">${escapeHtml(s.canceled)}</td>
    </tr>`).join("");
  $("hmEmpty").hidden = rows.length > 0;
}

function selectStep(elementId) {
  state.hmStep = elementId;
  renderHeatmap();
  loadWaiting(elementId);
}

function loadWaiting(elementId) {
  const step = state.heat && state.heat.steps.find((s) => s.elementId === elementId);
  const processId = state.hmProcess;
  $("hmStepBox").hidden = false;
  $("hmStepTitle").textContent = step ? (step.name || step.elementId) : elementId;
  if (!step || !step.here) {
    $("hmStepInfo").textContent = "No instance is at this step right now.";
    $("hmWaiting").innerHTML = "";
    return;
  }
  $("hmStepInfo").textContent = `${step.here} here${step.incidents ? `, ${step.incidents} with an incident` : ""}. The ones waiting longest:`;
  api(`/ops/heatmap/${encodeURIComponent(processId)}/steps/${encodeURIComponent(elementId)}?limit=10`)
    .then((res) => {
      if (state.hmStep !== elementId || state.hmProcess !== processId) return;
      $("hmWaiting").innerHTML = res.instances.length ? res.instances.map((w) => `
        <li>
          ${w.orderId ? `<button type="button" class="link" data-order="${escapeHtml(w.orderId)}">${escapeHtml(w.orderId)}</button>`
            : `<span class="order-id">${escapeHtml(w.processInstanceKey)}</span>`}
          ${w.hasIncident ? '<span class="badge bad">Incident</span>' : ""}
          <span class="when" title="${escapeHtml(w.since)}">waiting since ${escapeHtml(ago(w.since))}</span>
        </li>`).join("") : `<li class="muted">The search data hasn't caught up yet</li>`;
    })
    .catch((e) => toast(e.message, true));
}

function setZoom(direction) {
  const steps = [0.5, 0.75, 1, 1.5];
  if (direction === 0) state.hmZoom = null;
  else {
    const current = state.hmZoom || 0.5;
    const i = steps.indexOf(current);
    state.hmZoom = steps[Math.max(0, Math.min(steps.length - 1, (i < 0 ? 0 : i) + direction))];
  }
  renderHeatmap();
}

// ---------- Promotions ----------

function renderCodes() {
  $("codeRows").innerHTML = state.codes.map((c) => `
    <tr>
      <td><span class="order-id">${escapeHtml(c.code)}</span></td>
      <td>${escapeHtml(c.description)}</td>
      <td class="num">${c.type === "PERCENT" ? `${Number(c.value)}%` : eur.format(c.value)}</td>
      <td class="num">${Number(c.minOrderAmount) > 0 ? eur.format(c.minOrderAmount) : "–"}</td>
      <td>${c.validUntil ? escapeHtml(new Date(c.validUntil).toLocaleDateString("en", { dateStyle: "medium", timeZone: "UTC" })) : "–"}</td>
      <td class="num">${escapeHtml(c.redemptions)}${c.maxRedemptions ? ` / ${escapeHtml(c.maxRedemptions)}` : ""}</td>
      <td>${badge(c.status, CODE_STATUS)}</td>
      <td><div class="row-actions"><button type="button" data-code="${escapeHtml(c.code)}">Edit</button></div></td>
    </tr>`).join("");
}

function openCodeDialog(code) {
  const form = $("codeForm");
  const c = state.codes.find((x) => x.code === code);
  state.editingCode = c ? c.code : null;
  $("codeDialogTitle").textContent = c ? `Edit ${c.code}` : "Add promo code";
  form.code.value = c ? c.code : "";
  form.code.readOnly = !!c;
  form.description.value = c ? c.description : "";
  form.type.value = c ? c.type : "PERCENT";
  form.value.value = c ? Number(c.value) : 10;
  form.minOrderAmount.value = c ? Number(c.minOrderAmount) : 0;
  form.validUntil.value = c && c.validUntil ? c.validUntil.slice(0, 10) : "";
  form.maxRedemptions.value = c && c.maxRedemptions ? c.maxRedemptions : "";
  form.active.checked = c ? c.active : true;
  $("codeErrors").hidden = true;
  $("codeDialog").showModal();
  (c ? form.description : form.code).focus();
}

async function saveCode(event) {
  event.preventDefault();
  const form = $("codeForm");
  const code = form.code.value.trim().toUpperCase();
  const errors = [];
  if (!/^[A-Z0-9-]{1,32}$/.test(code)) errors.push("Code: letters, digits and dashes only (max 32)");
  if (!form.description.value.trim()) errors.push("Description: required");
  if (errors.length) { showErrors("codeErrors", errors); return; }
  const body = {
    description: form.description.value.trim(),
    type: form.type.value,
    value: Number(form.value.value),
    minOrderAmount: form.minOrderAmount.value === "" ? 0 : Number(form.minOrderAmount.value),
    validUntil: form.validUntil.value ? `${form.validUntil.value}T23:59:59Z` : null,
    maxRedemptions: form.maxRedemptions.value === "" ? null : Number(form.maxRedemptions.value),
    active: form.active.checked,
  };
  $("saveCode").disabled = true;
  try {
    await api(`/promo-codes/${encodeURIComponent(code)}`, { method: "PUT", body });
    $("codeDialog").close();
    toast(`${code} saved`);
    refresh();
  } catch (e) {
    const label = { percentInRange: "Value", value: "Value", minOrderAmount: "Minimum order", maxRedemptions: "Maximum uses" };
    showErrors("codeErrors", e.data && e.data.errors
      ? Object.entries(e.data.errors).map(([f, m]) => `${label[f] || f}: ${m}`) : [e.message]);
  } finally {
    $("saveCode").disabled = false;
  }
}

// ---------- Gift cards ----------

function renderGiftCards() {
  const cards = state.giftCards || [];
  $("giftCardsEmpty").hidden = cards.length > 0;
  $("giftCardsTable").hidden = cards.length === 0;
  $("giftCardList").innerHTML = cards.filter((c) => c.balance > 0)
    .map((c) => `<option value="${escapeHtml(c.code)}">${escapeHtml(eur.format(c.balance))} left</option>`).join("");
  $("giftCardRows").innerHTML = cards.map((c) => {
    const restored = new Set(c.entries.filter((e) => e.kind === "RESTORED").map((e) => e.orderId));
    const credited = new Map(c.entries.filter((e) => e.kind === "RETURN_CREDIT").map((e) => [e.orderId, e.amount]));
    const used = c.entries.filter((e) => e.kind === "REDEEMED").map((e) => {
      const note = restored.has(e.orderId) ? " given back"
        : credited.has(e.orderId) ? ` (${eur.format(credited.get(e.orderId))} back by return)` : "";
      return `<button type="button" class="link" data-order="${escapeHtml(e.orderId)}">${escapeHtml(e.orderId)}</button>`
        + `<span class="muted">${escapeHtml(eur.format(-e.amount))}${escapeHtml(note)}</span>`;
    });
    return `
    <tr>
      <td><span class="order-id">${escapeHtml(c.code)}</span></td>
      <td>${c.recipientEmail ? escapeHtml(c.recipientEmail) : `<span class="muted">–</span>`}</td>
      <td class="num">${eur.format(c.initialAmount)}</td>
      <td class="num">${eur.format(c.balance)}</td>
      <td>${used.length ? used.map((u) => `<div>${u}</div>`).join("") : `<span class="muted">not used yet</span>`}</td>
      <td title="${escapeHtml(c.createdAt)}">${escapeHtml(ago(c.createdAt))}</td>
    </tr>`;
  }).join("");
}

function openGiftCardDialog() {
  const form = $("giftCardForm");
  form.reset();
  form.amount.value = 50;
  $("giftCardErrors").hidden = true;
  $("giftCardDialog").showModal();
  form.amount.focus();
}

async function saveGiftCard(event) {
  event.preventDefault();
  const form = $("giftCardForm");
  const body = { amount: Number(form.amount.value) };
  if (form.recipientEmail.value.trim()) body.recipientEmail = form.recipientEmail.value.trim();
  $("saveGiftCard").disabled = true;
  try {
    const card = await api("/gift-cards", { method: "POST", body });
    $("giftCardDialog").close();
    toast(`Gift card ${card.code} issued with ${eur.format(card.balance)}`);
    refresh();
  } catch (e) {
    const label = { amount: "Value", recipientEmail: "Recipient email" };
    showErrors("giftCardErrors", e.data && e.data.errors
      ? Object.entries(e.data.errors).map(([f, m]) => `${label[f] || f}: ${m}`) : [e.message]);
  } finally {
    $("saveGiftCard").disabled = false;
  }
}

// ---------- Subscriptions ----------

/** "PT2M" → "2 minutes", "PT168H" → "7 days": the server stores java.time.Duration text (no days). */
function formatInterval(iso) {
  const m = /^P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?)?$/.exec(iso || "");
  if (!m) return iso;
  let seconds = Math.round((Number(m[1] || 0) * 24 * 3600) + Number(m[2] || 0) * 3600 + Number(m[3] || 0) * 60 + Number(m[4] || 0));
  const parts = [];
  for (const [unit, size] of [["day", 86400], ["hour", 3600], ["minute", 60], ["second", 1]]) {
    const n = Math.floor(seconds / size);
    seconds -= n * size;
    if (n > 0) parts.push(`${n} ${unit}${n === 1 ? "" : "s"}`);
  }
  return parts.join(" ") || iso;
}

function nextOrderText(s) {
  if (s.status !== "ACTIVE" || !s.nextDeliveryAt) return `<span class="muted">–</span>`;
  const at = new Date(s.nextDeliveryAt);
  const running = s.orders.some((o) => !FINAL.has(o.status));
  return `<span title="${escapeHtml(s.nextDeliveryAt)}">${escapeHtml(at <= new Date() ? (running ? "after the running order" : "now") : ago(s.nextDeliveryAt))}</span>`
    + `<span class="sub">${escapeHtml(dateTime.format(at))}</span>`;
}

function renderSubscriptions() {
  const subs = state.subscriptions || [];
  $("subscriptionsEmpty").hidden = subs.length > 0;
  $("subscriptionsTable").hidden = subs.length === 0;
  $("subscriptionRows").innerHTML = subs.map((s) => {
    const id = escapeHtml(s.subscriptionId);
    const busy = !!s.pendingAction;
    const actions = SUBSCRIPTION_FINAL.has(s.status) ? "" : `
      ${s.status === "ACTIVE" ? `<button type="button" data-sub-action="skip" data-sub="${id}" ${busy ? "disabled" : ""}>Skip next</button>
      <button type="button" data-sub-action="pause" data-sub="${id}" ${busy ? "disabled" : ""}>Pause</button>` : ""}
      ${s.status === "PAUSED" ? `<button type="button" data-sub-action="resume" data-sub="${id}" ${busy ? "disabled" : ""}>Resume</button>` : ""}
      <button type="button" class="danger-outline" data-sub-action="cancel" data-sub="${id}" ${busy ? "disabled" : ""}>Cancel</button>`;
    const orders = s.orders.slice(-6).map((o) => `<button type="button" class="link" data-order="${escapeHtml(o.orderId)}" title="${escapeHtml(STATUS[o.status] ? STATUS[o.status].label : o.status)}">#${escapeHtml(o.orderId.slice(s.subscriptionId.length + 1))} ${escapeHtml(STATUS[o.status] ? STATUS[o.status].label : o.status)}</button>`).join("");
    return `
    <tr>
      <td><span class="order-id">${id}</span><span class="sub" title="${escapeHtml(s.createdAt)}">${escapeHtml(ago(s.createdAt))}</span></td>
      <td>${customerLink(s.customerEmail)}<span class="sub">${escapeHtml(s.customerTier)}</span></td>
      <td class="num">${eur.format(s.amount)}<span class="sub">${s.items.map((i) => `${escapeHtml(i.quantity)} × ${escapeHtml(i.sku)}`).join(", ")}</span></td>
      <td>${escapeHtml(formatInterval(s.interval))}</td>
      <td>${nextOrderText(s)}</td>
      <td class="sub-orders">${escapeHtml(s.ordersPlaced)}${s.maxDeliveries ? ` / ${escapeHtml(s.maxDeliveries)}` : ""} placed<span class="sub">${escapeHtml(s.ordersDelivered)} delivered</span><div>${orders}</div></td>
      <td>${badge(s.status, SUBSCRIPTION_STATUS)}${busy ? `<span class="sub">${escapeHtml(PENDING_LABEL[s.pendingAction] || s.pendingAction)}</span>` : ""}</td>
      <td><div class="row-actions">${actions}</div></td>
    </tr>`;
  }).join("");
}

function subscriptionAction(button, id, action) {
  const verbs = {
    skip: ["Skipping…", `${id}: the next order moves one interval later`],
    pause: ["Pausing…", `${id}: pause sent`],
    resume: ["Resuming…", `${id}: resume sent; the next order comes one interval from now`],
    cancel: ["Cancelling…", `${id}: cancel sent`],
  };
  if (action === "cancel" && !confirm(`Cancel subscription ${id}? A running order still finishes; no new orders are placed.`)) return;
  runAction(button, verbs[action][0],
    () => api(`/subscriptions/${encodeURIComponent(id)}/${action}`, { method: "POST" }), verbs[action][1]);
}

function openSubscriptionDialog() {
  const form = $("subscriptionForm");
  form.reset();
  form.customerEmail.value = "subscriber@example.com";
  form.sku.value = "SKU-1";
  form.quantity.value = 1;
  form.amount.value = 30;
  form.interval.value = "PT2M";
  form.deliveries.value = 3;
  $("subscriptionErrors").hidden = true;
  $("subscriptionDialog").showModal();
  form.customerEmail.focus();
}

async function saveSubscription(event) {
  event.preventDefault();
  const form = $("subscriptionForm");
  const body = {
    customerEmail: form.customerEmail.value.trim(),
    customerTier: form.customerTier.value,
    amount: Number(form.amount.value),
    paymentMethod: form.paymentMethod.value,
    items: [{ sku: form.sku.value.trim(), quantity: Number(form.quantity.value) }],
    interval: form.interval.value,
    deliveries: form.deliveries.value === "" ? null : Number(form.deliveries.value),
  };
  $("saveSubscription").disabled = true;
  try {
    const s = await api("/subscriptions", { method: "POST", body });
    $("subscriptionDialog").close();
    toast(`${s.subscriptionId} started: the first order is placed now`);
    refresh();
  } catch (e) {
    const label = { customerEmail: "Customer email", amount: "Amount", interval: "Every", deliveries: "Number of orders" };
    showErrors("subscriptionErrors", e.data && e.data.errors
      ? Object.entries(e.data.errors).map(([f, m]) => `${label[f] || f}: ${m}`) : [e.message]);
  } finally {
    $("saveSubscription").disabled = false;
  }
}

// Live price preview in the order form: evaluates the DMN table in Camunda via POST /promotions/quote
let quoteTimer = null;
let quoteSeq = 0;

function scheduleQuote() {
  clearTimeout(quoteTimer);
  quoteTimer = setTimeout(updateQuote, 350);
}

async function updateQuote() {
  const body = orderBody();
  updateShipQuote(body);
  const box = $("pricePreview");
  if (!(body.amount > 0) || body.items.some((i) => !i.sku || !(i.quantity > 0))) { box.hidden = true; return; }
  const seq = ++quoteSeq;
  try {
    const q = await api("/promotions/quote", { method: "POST", body });
    if (seq !== quoteSeq) return; // an older answer arriving late
    const rows = [`<span>Subtotal</span><span>${eur.format(q.subtotal)}</span>`];
    q.applied.forEach((label) => rows.push(`<span class="minus">${escapeHtml(label)}</span><span></span>`));
    if (q.discount > 0) rows.push(`<span class="minus">Discount</span><span class="minus">−${eur.format(q.discount)}</span>`);
    rows.push(`<span class="total">Customer pays</span><span class="total">${eur.format(q.total)}</span>`);
    if (q.promoCode) {
      const ok = q.promoCodeStatus === "APPLIED";
      rows.push(`<span class="code-note ${ok ? "ok" : ""}">${escapeHtml(q.promoCode)}: ${escapeHtml(ok ? "applied" : q.promoCodeStatus)}</span>`);
    }
    if (body.giftCardCode) {
      // Preview only: the balance is taken when the order is paid (after approval)
      const card = (state.giftCards || []).find((c) => c.code === body.giftCardCode.toUpperCase());
      if (!card) {
        rows.push(`<span class="code-note">${escapeHtml(body.giftCardCode)}: unknown gift card</span>`);
      } else {
        const fromCard = Math.min(card.balance, q.total);
        rows.push(`<span class="minus">Gift card ${escapeHtml(card.code)}</span><span class="minus">−${eur.format(fromCard)}</span>`);
        rows.push(`<span>By card</span><span>${eur.format(q.total - fromCard)}</span>`);
      }
    }
    box.innerHTML = rows.join("");
    box.hidden = false;
  } catch (e) {
    if (seq !== quoteSeq) return;
    box.innerHTML = `<span class="muted">${escapeHtml(e.status === 400 ? "Fix the fields to see the price" : "Price preview not available (is Camunda running?)")}</span>`;
    box.hidden = false;
  }
}

// Shipping preview: evaluates the shipping-carrier decision graph via POST /shipping/quote
let shipSeq = 0;

async function updateShipQuote(body) {
  const box = $("shipPreview");
  if (body.items.some((i) => !i.sku || !(i.quantity > 0))) { box.hidden = true; return; }
  const seq = ++shipSeq;
  try {
    const q = await api("/shipping/quote", { method: "POST",
      body: { shippingCountry: body.shippingCountry, expressShipping: body.expressShipping, items: body.items } });
    if (seq !== shipSeq) return;
    const by = Object.fromEntries(q.decisions.map((d) => [d.decisionId, d]));
    const out = (id) => by[id] && by[id].outputs.length ? by[id].outputs[0].value.replace(/"/g, "") : "?";
    const c = q.choice;
    box.innerHTML = c
      ? `<strong>${escapeHtml(c.carrier)} ${escapeHtml(c.service)}</strong>, ${escapeHtml(c.days)} day${c.days === 1 ? "" : "s"} · carrier charges the shop ${eur.format(c.cost)}
         <span class="muted">(zone ${escapeHtml(out("shippingZone"))}, parcel ${escapeHtml(out("parcelSize"))}${body.expressShipping ? ", express" : ""})</span>`
      : `<span class="muted">No carrier rule matched</span>`;
    box.hidden = false;
  } catch (e) {
    if (seq !== shipSeq) return;
    box.hidden = true;
  }
}

function renderShipWhy(orderId, res) {
  if (state.selectedId !== orderId) return;
  const box = $("dShipWhy");
  box.hidden = !res || !res.decided;
  if (box.hidden) return;
  $("dShipChain").innerHTML = res.decisions.map((d) => `
    <li>
      <strong>${escapeHtml(d.name || d.decisionId)}</strong>
      <span class="muted">(${escapeHtml(d.decisionId)})</span>
      <div class="small">In: ${d.inputs.map((i) => `${escapeHtml(i.name)} = <code>${escapeHtml(i.value)}</code>`).join(", ") || "–"}</div>
      <div class="small">Rule ${escapeHtml(d.ruleIndex ?? "–")} (${escapeHtml(d.ruleId || "none matched")}) gave ${d.outputs.map((o) => `${escapeHtml(o.name)} = <code>${escapeHtml(o.value)}</code>`).join(", ") || "nothing"}</div>
    </li>`).join("");
}

function loadShipWhy(order) {
  const id = order.orderId;
  if (!order.shipping || !order.shipping.carrier) { $("dShipWhy").hidden = true; return; }
  if (state.shipWhy && state.shipWhy.orderId === id) { renderShipWhy(id, state.shipWhy); return; }
  api(`/orders/${encodeURIComponent(id)}/shipping-decision`)
    .then((res) => { if (res.decided) state.shipWhy = res; renderShipWhy(id, res); })
    .catch(() => {});
}

// ---------- Timeline (element instance history) ----------

/** 850 -> "0.9 s", 75000 -> "1 min 15 s", 7200000 -> "2 h 0 min". */
function duration(ms) {
  if (ms == null) return "–";
  const s = ms / 1000;
  if (ms < 1000) return `${Math.round(ms)} ms`;
  if (s < 10) return `${s.toFixed(1)} s`;
  if (s < 60) return `${Math.round(s)} s`;
  if (s < 3600) return `${Math.floor(s / 60)} min ${Math.round(s % 60)} s`;
  if (s < 86400) return `${Math.floor(s / 3600)} h ${Math.floor((s % 3600) / 60)} min`;
  return `${Math.floor(s / 86400)} d ${Math.floor((s % 86400) / 3600)} h`;
}

const CONTAINER_TYPES = new Set(["SUB_PROCESS", "EVENT_SUB_PROCESS", "AD_HOC_SUB_PROCESS", "CALL_ACTIVITY"]);
const STEP_STATE = { ACTIVE: ["running", "info"], COMPLETED: ["done", "ok"], TERMINATED: ["stopped", "warn"] };
const timeOnly = new Intl.DateTimeFormat("en", { hour: "2-digit", minute: "2-digit", second: "2-digit" });

function loadTimeline() {
  const id = state.selectedId;
  if (!id || !$("dTimeline").open) return;
  api(`/orders/${encodeURIComponent(id)}/timeline`)
    .then((t) => { if (state.selectedId === id) renderTimeline(t); })
    .catch((e) => { $("dTimelineBody").innerHTML = `<p class="small bad-text">${escapeHtml(e.message)}</p>`; });
}

function renderTimeline(t) {
  if (!t.available) {
    $("dTimelineBody").innerHTML = `<p class="small muted">${escapeHtml(t.message)}</p>`;
    return;
  }
  const root = t.instances[0];
  const longest = Math.max(1, ...t.entries.filter((e) => !CONTAINER_TYPES.has(e.type)).map((e) => e.durationMs || 0));
  const head = `
    <p class="small">${escapeHtml(root.processId)} v${escapeHtml(root.version)}: ${root.endedAt ? "took" : "running for"} <strong>${duration(root.durationMs)}</strong>
      ${t.instances.length > 1 ? ` · called ${t.instances.slice(1).map((i) => `${escapeHtml(i.processId)} (${duration(i.durationMs)})`).join(", ")}` : ""}
      ${t.slowest.length ? `<br>Longest: ${t.slowest.map((e) => `${escapeHtml(e.name)} <strong>${duration(e.durationMs)}</strong>`).join(", ")}` : ""}
      ${t.instances.some((i) => i.truncated) ? '<br><span class="bad-text">Very long history: only the first 1000 entries per instance are shown.</span>' : ""}</p>`;
  const rows = t.entries.map((e) => {
    const [label, tone] = STEP_STATE[e.state] || [e.state.toLowerCase(), "info"];
    const container = CONTAINER_TYPES.has(e.type);
    return `
    <li class="depth-${Math.min(e.depth, 3)}${container ? " container" : ""}">
      <span class="tl-time">${e.startedAt ? escapeHtml(timeOnly.format(new Date(e.startedAt))) : ""}</span>
      <span class="tl-name">${escapeHtml(e.name)}<span class="muted small"> ${escapeHtml(e.type.toLowerCase().replaceAll("_", " "))}${e.depth > 0 ? ` · ${escapeHtml(e.processId)}` : ""}</span></span>
      <span class="badge ${tone}">${escapeHtml(label)}</span>
      <span class="tl-dur">${container ? "" : `<progress max="${longest}" value="${e.durationMs || 0}"></progress>`}${duration(e.durationMs)}</span>
      ${e.incident ? `<div class="tl-incident ${e.incident.state === "ACTIVE" ? "bad-text" : "muted"}">Incident (${escapeHtml(e.incident.state === "ACTIVE" ? "open" : e.incident.state.toLowerCase())}): ${escapeHtml(e.incident.message || e.incident.errorType)}</div>` : ""}
    </li>`;
  }).join("");
  $("dTimelineBody").innerHTML = head + `<ol class="timeline-list">${rows}</ol>`;
}

function shippingText(order) {
  const s = order.shipping;
  if (!s) return null;
  const to = `to ${s.country}${s.express ? ", express" : ""}`;
  return s.carrier
    ? `${s.carrier} ${s.service || ""} ${to}, ${s.days} day${s.days === 1 ? "" : "s"} · carrier cost ${eur.format(s.cost)}`
    : `${to} (the carrier is chosen when the order ships)`;
}

// ---------- New order dialog ----------

function addItemRow(sku = "", quantity = 1) {
  const row = document.createElement("div");
  row.className = "item-row";
  row.innerHTML = `
    <input name="sku" list="skuList" placeholder="SKU, e.g. SKU-1" maxlength="64" aria-label="SKU" value="${escapeHtml(sku)}">
    <input name="quantity" type="number" min="1" max="1000" aria-label="Quantity" value="${escapeHtml(quantity)}">
    <button type="button" class="icon" aria-label="Remove item">×</button>`;
  row.querySelector("button").addEventListener("click", () => { row.remove(); updateRemoveButtons(); scheduleQuote(); });
  $("itemRows").appendChild(row);
  updateRemoveButtons();
}

function updateRemoveButtons() {
  const rows = $("itemRows").querySelectorAll(".item-row");
  rows.forEach((r) => { r.querySelector("button").disabled = rows.length === 1; });
}

function applyPreset(name) {
  const p = PRESETS[name];
  const form = $("orderForm");
  const email = form.customerEmail.value;
  form.customerEmail.value = p.email || (!email || PRESET_EMAILS.has(email) ? "anna@example.com" : email);
  form.customerTier.value = p.tier || "STANDARD";
  form.amount.value = p.amount;
  form.paymentMethod.value = p.paymentMethod || "VISA";
  form.simulateShippingOutage.checked = !!p.outage;
  form.promoCode.value = p.promoCode || "";
  form.giftCardCode.value = "";
  form.shippingCountry.value = "DE";
  form.expressShipping.checked = false;
  $("itemRows").innerHTML = "";
  p.items.forEach(([sku, q]) => addItemRow(sku, q));
  scheduleQuote();
  document.querySelectorAll("#presets .chip").forEach((c) => c.classList.toggle("active", c.dataset.preset === name));
}

/** Fills the order form from an old order. The server says what it left out and what may go wrong. */
async function trackingLink() {
  const id = state.selectedId;
  try {
    const link = await api(`/orders/${encodeURIComponent(id)}/tracking-link`);
    const url = new URL(link.path, location.origin).href;
    window.open(url, "_blank", "noopener");
    await navigator.clipboard.writeText(url).then(() => toast("Tracking link copied: the customer can open it without a login"),
      () => toast("Tracking link opened in a new tab"));
  } catch (e) {
    toast(e.message, true);
  }
}

async function orderAgain() {
  const id = state.selectedId;
  if (!id) return;
  let draft;
  try {
    draft = await api(`/orders/${encodeURIComponent(id)}/again`);
  } catch (e) {
    toast(e.message, true);
    return;
  }
  openDialog();
  const form = $("orderForm");
  form.customerEmail.value = draft.customerEmail;
  form.customerTier.value = draft.customerTier;
  form.amount.value = draft.amount;
  form.shippingAddress.value = draft.shippingAddress || "";
  const country = draft.shippingCountry || "DE";
  if (![...form.shippingCountry.options].some((o) => o.value === country)) form.shippingCountry.add(new Option(country, country));
  form.shippingCountry.value = country;
  form.expressShipping.checked = draft.expressShipping;
  $("itemRows").innerHTML = "";
  (draft.items.length ? draft.items : [{ sku: "", quantity: 1 }]).forEach((i) => addItemRow(i.sku, i.quantity));
  document.querySelectorAll("#presets .chip").forEach((c) => c.classList.remove("active"));
  $("againBox").hidden = false;
  $("againBox").innerHTML = `<strong>Copied from ${escapeHtml(draft.copyOf)}.</strong> Change what you like, then place it.${draft.notes.length
    ? `<ul>${draft.notes.map((n) => `<li>${escapeHtml(n)}</li>`).join("")}</ul>` : ""}`;
  scheduleQuote();
}

function openDialog() {
  $("formErrors").hidden = true;
  $("againBox").hidden = true;
  applyPreset("happy");
  if (!$("orderForm").shippingAddress.value) $("orderForm").shippingAddress.value = "Main Street 1, 10115 Berlin";
  $("orderDialog").showModal();
  $("orderForm").customerEmail.focus();
}

function showErrors(listId, messages) {
  $(listId).innerHTML = messages.map((m) => `<li>${escapeHtml(m)}</li>`).join("");
  $(listId).hidden = messages.length === 0;
}

function showFormErrors(messages) {
  showErrors("formErrors", messages);
}

function orderBody() {
  const form = $("orderForm");
  const items = [...$("itemRows").querySelectorAll(".item-row")].map((r) => ({
    sku: r.querySelector('[name="sku"]').value.trim(),
    quantity: Number(r.querySelector('[name="quantity"]').value),
  }));
  const body = {
    customerEmail: form.customerEmail.value.trim(),
    customerTier: form.customerTier.value,
    amount: Number(form.amount.value),
    paymentMethod: form.paymentMethod.value,
    simulateShippingOutage: form.simulateShippingOutage.checked,
    items,
  };
  const code = form.promoCode.value.trim();
  if (code) body.promoCode = code;
  const giftCard = form.giftCardCode.value.trim();
  if (giftCard) body.giftCardCode = giftCard;
  const address = form.shippingAddress.value.trim();
  if (address) body.shippingAddress = address;
  body.shippingCountry = form.shippingCountry.value;
  body.expressShipping = form.expressShipping.checked;
  return body;
}

async function submitOrder(event) {
  event.preventDefault();
  const body = orderBody();
  const button = $("submitOrder");
  button.disabled = true;
  try {
    const later = $("fPlaceAt").value;
    if (later) {
      const s = await api("/scheduled-orders", { method: "POST", body: { placeAt: new Date(later).toISOString(), order: body } });
      $("orderDialog").close();
      $("fPlaceAt").value = "";
      toast(`Scheduled ${s.scheduleId} for ${dateTime.format(new Date(s.placeAt))}`);
      loadScheduled();
      return;
    }
    const order = await api("/orders", { method: "POST", body });
    $("orderDialog").close();
    toast(`Order ${order.orderId} placed`);
    await refresh();
    select(order.orderId);
  } catch (e) {
    if (e.status === 400 && e.data && e.data.errors) {
      showFormErrors(Object.entries(e.data.errors).map(([field, msg]) => `${field.replace(/^order\./, "")}: ${msg}`));
    } else {
      showFormErrors([e.message]);
    }
  } finally {
    button.disabled = false;
  }
}

// ---------- Scheduled orders ----------

const SCHED_STATUS = { SCHEDULED: ["waiting", "info"], PLACED: ["placed", "ok"], REFUSED: ["not placed", "bad"], CANCELLED: ["cancelled", ""] };

function loadScheduled() {
  api("/scheduled-orders?limit=10").then(renderScheduled).catch(() => {});
}

function renderScheduled(r) {
  const hour = Date.now() - 3600000;
  const recent = r.latest.filter((s) => new Date(s.updatedAt).getTime() > hour).slice(0, 3);
  $("schedBox").hidden = !r.upcoming.length && !recent.length;
  const line = (s) => {
    const [label, tone] = SCHED_STATUS[s.status] || [s.status, ""];
    return `<li><span><strong>${escapeHtml(s.scheduleId)}</strong> ${customerLink(s.customerEmail)} · ${eur.format(s.amount)}
        <span class="badge ${tone}">${label}</span>${s.reason && s.status === "REFUSED" ? ` <span class="small bad-text">${escapeHtml(s.reason)}</span>` : ""}</span>
      <span class="muted small">${s.status === "SCHEDULED" ? `at ${escapeHtml(dateTime.format(new Date(s.placeAt)))} (${escapeHtml(until(s.placeAt))})` : escapeHtml(ago(s.updatedAt))}
        ${s.orderId && s.status === "PLACED" ? `<button type="button" class="link" data-sched-order="${escapeHtml(s.orderId)}">${escapeHtml(s.orderId)}</button>` : ""}
        ${s.status === "SCHEDULED" ? `<button type="button" class="link" data-sched-cancel="${escapeHtml(s.scheduleId)}" title="Cancels before the time comes: publishes ScheduledOrderCancelled, so the event-based gateway takes the message path and no order is placed">Cancel</button>` : ""}</span></li>`;
  };
  $("schedList").innerHTML = r.upcoming.map(line).join("") + recent.map(line).join("")
    + (r.scheduled > r.upcoming.length ? `<li class="muted small">and ${count.format(r.scheduled - r.upcoming.length)} more waiting</li>` : "");
}

/** "in 5 min" for a moment ahead. */
function until(iso) {
  const ms = new Date(iso).getTime() - Date.now();
  return ms <= 0 ? "now" : `in ${duration(Math.round(ms / 1000) * 1000)}`;
}

function scheduledClick(e) {
  const open = e.target.closest("[data-sched-order]");
  if (open) { select(open.dataset.schedOrder); return; }
  const cancel = e.target.closest("[data-sched-cancel]");
  if (!cancel) return;
  const id = cancel.dataset.schedCancel;
  if (!confirm(`Cancel scheduled order ${id}? Nothing will be ordered.`)) return;
  cancel.disabled = true;
  api(`/scheduled-orders/${encodeURIComponent(id)}/cancel`, { method: "POST" })
    .then(() => { toast(`Cancel sent for ${id}`); setTimeout(loadScheduled, 2000); })
    .catch((err) => { cancel.disabled = false; toast(err.message, true); });
}

// ---------- Wiring ----------

function init() {
  $("newOrderBtn").addEventListener("click", openDialog);
  $("emptyNewOrder").addEventListener("click", openDialog);
  $("closeDialog").addEventListener("click", () => $("orderDialog").close());
  $("cancelDialog").addEventListener("click", () => $("orderDialog").close());
  $("addItem").addEventListener("click", () => addItemRow());
  $("orderForm").addEventListener("submit", submitOrder);
  $("dAddressForm").addEventListener("submit", changeAddress);
  $("orderForm").addEventListener("input", scheduleQuote);
  $("orderForm").addEventListener("change", scheduleQuote);
  document.querySelectorAll("#presets .chip").forEach((c) => c.addEventListener("click", () => applyPreset(c.dataset.preset)));

  $("filters").addEventListener("click", (e) => {
    const chip = e.target.closest(".chip");
    if (!chip) return;
    state.filter = chip.dataset.filter;
    document.querySelectorAll("#filters .chip").forEach((c) => c.classList.toggle("active", c === chip));
    renderTable();
  });
  $("search").addEventListener("input", (e) => { state.search = e.target.value; renderTable(); });
  $("tagFilter").addEventListener("change", (e) => pickTag(e.target.value));
  $("tagForm").addEventListener("submit", addTag);
  $("dTagList").addEventListener("click", (e) => {
    const b = e.target.closest("[data-untag]");
    if (b) removeTag(b);
  });

  $("orderRows").addEventListener("click", (e) => {
    const row = e.target.closest("tr[data-id]");
    if (row) select(row.dataset.id);
  });
  $("orderRows").addEventListener("keydown", (e) => {
    const row = e.target.closest("tr[data-id]");
    if (row && (e.key === "Enter" || e.key === " ")) { e.preventDefault(); select(row.dataset.id); }
  });

  document.querySelectorAll(".view-tab").forEach((t) => t.addEventListener("click", () => showView(t.dataset.view)));
  $("tileLowStock").addEventListener("click", () => showView("inventory"));
  $("addProduct").addEventListener("click", () => openProductDialog(null));
  $("runStockReport").addEventListener("click", runStockReport);
  $("stockReportMore").addEventListener("click", () => { state.reportExpanded = !state.reportExpanded; renderStockReport(); });
  $("closeProduct").addEventListener("click", () => $("productDialog").close());
  $("cancelProduct").addEventListener("click", () => $("productDialog").close());
  $("productForm").addEventListener("submit", saveProduct);
  $("productRows").addEventListener("click", (e) => {
    const restockBtn = e.target.closest("button[data-restock]");
    if (restockBtn) restockProduct(restockBtn, restockBtn.dataset.restock);
    const editBtn = e.target.closest("button[data-edit]");
    if (editBtn) openProductDialog(editBtn.dataset.edit);
    const historyBtn = e.target.closest("button[data-history]");
    if (historyBtn) openStockHistory(historyBtn.dataset.history);
    const recallBtn = e.target.closest("button[data-recall]");
    if (recallBtn) openRecallDialog(recallBtn.dataset.recall);
  });
  $("closeRecall").addEventListener("click", () => $("recallDialog").close());
  $("cancelRecall").addEventListener("click", () => $("recallDialog").close());
  $("recallForm").addEventListener("submit", submitRecall);
  $("recallRows").addEventListener("click", (e) => {
    const orderBtn = e.target.closest("button[data-order]");
    if (orderBtn) { showView("orders"); select(orderBtn.dataset.order); }
    const returnBtn = e.target.closest("button[data-return]");
    if (returnBtn) selectReturn(returnBtn.dataset.return);
  });

  $("tileReturns").addEventListener("click", () => showView("returns"));
  $("addCode").addEventListener("click", () => openCodeDialog(null));
  $("closeCode").addEventListener("click", () => $("codeDialog").close());
  $("cancelCode").addEventListener("click", () => $("codeDialog").close());
  $("codeForm").addEventListener("submit", saveCode);
  $("codeRows").addEventListener("click", (e) => {
    const editBtn = e.target.closest("button[data-code]");
    if (editBtn) openCodeDialog(editBtn.dataset.code);
  });
  $("addGiftCard").addEventListener("click", openGiftCardDialog);
  $("closeGiftCard").addEventListener("click", () => $("giftCardDialog").close());
  $("cancelGiftCard").addEventListener("click", () => $("giftCardDialog").close());
  $("giftCardForm").addEventListener("submit", saveGiftCard);
  $("giftCardRows").addEventListener("click", (e) => {
    const orderBtn = e.target.closest("button[data-order]");
    if (orderBtn) { showView("orders"); select(orderBtn.dataset.order); }
  });
  $("addSubscription").addEventListener("click", openSubscriptionDialog);
  $("closeSubscription").addEventListener("click", () => $("subscriptionDialog").close());
  $("cancelSubscription").addEventListener("click", () => $("subscriptionDialog").close());
  $("subscriptionForm").addEventListener("submit", saveSubscription);
  $("subscriptionRows").addEventListener("click", (e) => {
    const actionBtn = e.target.closest("button[data-sub-action]");
    if (actionBtn) subscriptionAction(actionBtn, actionBtn.dataset.sub, actionBtn.dataset.subAction);
    const orderBtn = e.target.closest("button[data-order]");
    if (orderBtn) { showView("orders"); select(orderBtn.dataset.order); }
  });
  $("returnRows").addEventListener("click", (e) => {
    const row = e.target.closest("tr[data-return]");
    if (row) selectReturn(row.dataset.return);
  });
  $("returnRows").addEventListener("keydown", (e) => {
    const row = e.target.closest("tr[data-return]");
    if (row && (e.key === "Enter" || e.key === " ")) { e.preventDefault(); selectReturn(row.dataset.return); }
  });
  $("dReturns").addEventListener("click", (e) => {
    const link = e.target.closest("button[data-return]");
    if (link) selectReturn(link.dataset.return);
  });
  $("btnRequestReturn").addEventListener("click", openReturnDialog);
  $("btnSupportCase").addEventListener("click", openCaseDialog);
  $("btnAgain").addEventListener("click", orderAgain);
  $("btnTrack").addEventListener("click", trackingLink);
  $("dRepairOptions").addEventListener("click", (e) => {
    const button = e.target.closest("button[data-repair]");
    if (button) runRepair(button, button.dataset.repair);
  });
  $("opsRefresh").addEventListener("click", loadOps);
  $("demandDays").addEventListener("change", loadDemand);
  $("scoreDays").addEventListener("change", loadScorecard);
  $("wlForm").addEventListener("submit", joinWaitlist);
  $("fbDays").addEventListener("change", loadFeedback);
  $("fbBody").addEventListener("submit", answerFeedback);
  $("fbBody").addEventListener("click", feedbackClick);
  $("wlBody").addEventListener("click", waitlistClick);
  $("retDays").addEventListener("change", loadReturnsReport);
  $("alertsBody").addEventListener("click", alertClick);
  $("blForm").addEventListener("submit", addBlocklistEntry);
  $("mcSeverity").addEventListener("change", loadModelCheck);
  $("blBody").addEventListener("click", blocklistClick);
  $("actSearch").addEventListener("input", () => { clearTimeout(state.activityTimer); state.activityTimer = setTimeout(() => loadActivity(), 250); });
  $("actFailed").addEventListener("change", () => loadActivity());
  $("whForm").addEventListener("submit", addWebhook);
  $("scForm").addEventListener("submit", startStockCount);
  $("dgNow").addEventListener("click", sendDigestNow);
  $("scBody").addEventListener("click", stockCountClick);
  $("whBody").addEventListener("click", webhooksClick);
  $("actMore").addEventListener("click", () => loadActivity(true));
  $("actBody").addEventListener("click", (e) => {
    const b = e.target.closest("[data-act-order]");
    if (b) { showView("orders"); select(b.dataset.actOrder); }
  });
  $("apDays").addEventListener("change", loadApprovals);
  $("ttDays").addEventListener("change", loadTaskTimes);
  $("apBody").addEventListener("click", (e) => {
    const b = e.target.closest("[data-ap-order]");
    if (b) { showView("orders"); select(b.dataset.apOrder); }
  });
  $("hbBox").addEventListener("toggle", loadHandbook);
  $("resBody").addEventListener("click", (e) => {
    const button = e.target.closest("[data-res]");
    if (button) fetchResource(button);
  });
  $("taskMe").value = localStorage.getItem("deskUser") || "Anna";
  $("taskMe").addEventListener("change", () => { localStorage.setItem("deskUser", taskMe()); loadTasks(); });
  $("taskGroup").addEventListener("change", loadTasks);
  $("dTimeline").addEventListener("toggle", loadTimeline);
  $("dCompare").addEventListener("toggle", fillCompareOrders);
  $("compareForm").addEventListener("submit", compareOrders);
  $("dMessages").addEventListener("toggle", loadOrderMessages);
  $("dVariables").addEventListener("toggle", loadVariables);
  $("dPath").addEventListener("toggle", () => loadPath());
  $("dNotifications").addEventListener("toggle", loadOrderNotifications);
  $("noteForm").addEventListener("submit", addNote);
  $("noteList").addEventListener("click", (e) => { const b = e.target.closest("[data-note]"); if (b) deleteNote(b); });
  $("dTimers").addEventListener("toggle", loadOrderTimers);
  $("dMove").addEventListener("toggle", () => loadMove());
  $("slowFactor").addEventListener("change", loadSlowSteps);
  $("dVariablesBody").addEventListener("click", variableClick);
  $("msgForm").addEventListener("submit", sendMessage);
  $("findForm").addEventListener("submit", findInstances);
  $("decSample").addEventListener("change", loadDecision);
  $("rateRows").addEventListener("input", updateRateButtons);
  $("rateReset").addEventListener("click", () => { state.ratesDirty = false; renderRates(); });
  $("ratesForm").addEventListener("submit", (e) => {
    e.preventDefault();
    const changes = rateChanges();
    if (changes.length === 0) return;
    const r = state.rates;
    if (!confirm(`Deploy ${changes.length} changed row${changes.length === 1 ? "" : "s"} as version ${r.version + 1} of shipping-carrier?`)) return;
    $("rateDeploy").disabled = true;
    api("/shipping/rates", { method: "PUT", body: { baseVersion: r.version, rules: changes, note: $("rateNote").value.trim() || null } })
      .then((res) => {
        toast(`Shipping rates deployed as version ${res.version}`);
        $("rateNote").value = "";
        state.rates = res; state.ratesDirty = false; renderRates();
        setTimeout(loadRates, 1500);
      })
      .catch((e) => { toast(e.message, true); updateRateButtons(); });
  });
  document.querySelectorAll("[data-task-view]").forEach((c) => c.addEventListener("click", () => {
    state.taskView = c.dataset.taskView;
    loadTasks();
  }));
  document.querySelectorAll("[data-bulk-kind]").forEach((c) => c.addEventListener("click", () => {
    state.bulkKind = c.dataset.bulkKind;
    state.bulkSelected = new Set();
    state.bulkCandidates = [];
    $("bulkRows").innerHTML = "";
    $("bulkEmpty").hidden = false;
    $("bulkEmpty").innerHTML = "<p>Loading…</p>";
    loadBulk();
  }));
  $("bulkAll").addEventListener("change", (e) => {
    state.bulkSelected = new Set(e.target.checked ? (state.bulkCandidates || []).map((c) => c.orderId) : []);
    renderBulk();
  });
  $("bulkRetry").addEventListener("click", () => runBulk("RETRY_INCIDENTS"));
  $("bulkMove").addEventListener("click", () => runBulk("MOVE_TO_LATEST"));
  $("tpWindow").addEventListener("change", () => { showThroughputTip(null); loadThroughput(); });
  new ResizeObserver(() => {
    if (state.tp && $("tpFlow") && $("tpFlow").clientWidth && Math.abs($("tpFlow").clientWidth - state.tpWidth) > 1) { drawThroughput(); showThroughputTip(null); }
  }).observe($("tpBody"));
  $("ctWindow").addEventListener("change", loadCycleTimes);
  $("ctTarget").addEventListener("change", loadCycleTimes);
  $("hmProcess").addEventListener("change", (e) => {
    state.hmProcess = e.target.value; state.hmStep = null; state.heat = null;
    $("hmStepBox").hidden = true;
    loadHeatmap(true);
  });
  $("hmWindows").addEventListener("click", (e) => {
    const chip = e.target.closest("button[data-window]");
    if (!chip) return;
    state.hmWindow = chip.dataset.window;
    document.querySelectorAll("#hmWindows .chip").forEach((c) => c.classList.toggle("active", c === chip));
    loadHeatmap(false);
  });
  $("hmRefresh").addEventListener("click", () => loadHeatmap(false));
  $("hmZoomOut").addEventListener("click", () => setZoom(-1));
  $("hmZoomIn").addEventListener("click", () => setZoom(1));
  $("hmZoomFit").addEventListener("click", () => setZoom(0));
  $("hmDiagram").addEventListener("click", (e) => {
    const g = e.target.closest("g.clickable[data-step]");
    if (g) selectStep(g.dataset.step);
  });
  $("hmRows").addEventListener("click", (e) => {
    const row = e.target.closest("tr[data-step]");
    if (row) selectStep(row.dataset.step);
  });
  $("hmWaiting").addEventListener("click", (e) => {
    const orderBtn = e.target.closest("button[data-order]");
    if (orderBtn) { showView("orders"); select(orderBtn.dataset.order); }
  });
  $("opsRows").addEventListener("click", (e) => {
    const button = e.target.closest("button[data-migrate]");
    if (button) migrateVersion(button, button.dataset.migrate, button.dataset.version);
    const changes = e.target.closest("button[data-changes]");
    if (changes) loadChanges(changes.dataset.changes, changes.dataset.latest ? null : changes.dataset.version, null);
  });
  $("opsLog").addEventListener("click", (e) => {
    const orderBtn = e.target.closest("button[data-order]");
    if (orderBtn) { showView("orders"); select(orderBtn.dataset.order); }
  });
  $("decTrial").addEventListener("submit", runTrial);
  $("trialFill").addEventListener("click", () => {
    const order = $("trialOrder").value.trim();
    if (order) loadTrial(state.decisionId, order); else $("trialOrder").focus();
  });
  $("trialOrder").addEventListener("keydown", (e) => { if (e.key === "Enter") { e.preventDefault(); $("trialFill").click(); } });
  document.addEventListener("click", (e) => {
    const link = e.target.closest("[data-customer]");
    if (link) openCustomer(link.dataset.customer);
  });
  $("themeBtn").addEventListener("click", nextTheme);
  $("quickBtn").addEventListener("click", openQuick);
  document.addEventListener("keydown", (e) => {
    if ((e.ctrlKey || e.metaKey) && !e.altKey && !e.shiftKey && e.key.toLowerCase() === "k") { e.preventDefault(); openQuick(); }
  });
  $("quickInput").addEventListener("input", () => { clearTimeout(state.quickTimer); state.quickTimer = setTimeout(runQuick, 200); });
  $("quickInput").addEventListener("keydown", quickKey);
  $("quickHits").addEventListener("click", (e) => {
    const li = e.target.closest("[data-quick]");
    if (li) openHit(state.quickHits[Number(li.dataset.quick)]);
  });
  $("openSales").addEventListener("click", openSales);
  $("openDuplicates").addEventListener("click", openDuplicates);
  $("dupDays").addEventListener("change", loadDuplicates);
  $("dupWithin").addEventListener("change", loadDuplicates);
  $("dupBody").addEventListener("click", duplicatesClick);
  $("closeDuplicates").addEventListener("click", () => $("dupDialog").close());
  $("salesDays").addEventListener("change", loadSales);
  $("closeSales").addEventListener("click", () => $("salesDialog").close());
  $("salesBody").addEventListener("click", (e) => { if (e.target.closest("[data-customer]")) $("salesDialog").close(); });
  $("openCustomers").addEventListener("click", () => openCustomer(null));
  $("closeCustomer").addEventListener("click", () => $("customerDialog").close());
  $("closeStock").addEventListener("click", () => $("stockDialog").close());
  $("stockBody").addEventListener("click", (e) => {
    const b = e.target.closest("[data-stock-order]");
    if (b) { $("stockDialog").close(); showView("orders"); select(b.dataset.stockOrder); }
  });
  $("customerSearch").addEventListener("input", () => { clearTimeout(state.customerTimer); state.customerTimer = setTimeout(searchCustomers, 250); });
  $("customerBody").addEventListener("click", openFromCustomer);
  $("exportOrders").addEventListener("click", openExport);
  $("importOrders").addEventListener("click", openImport);
  $("importFile").addEventListener("change", checkImport);
  $("importForm").addEventListener("submit", runImport);
  $("closeImport").addEventListener("click", () => $("importDialog").close());
  $("cancelImport").addEventListener("click", () => $("importDialog").close());
  $("importReport").addEventListener("click", (e) => {
    const b = e.target.closest("[data-import-order]");
    if (b) { $("importDialog").close(); showView("orders"); select(b.dataset.importOrder); }
  });
  $("closeExport").addEventListener("click", () => $("exportDialog").close());
  $("cancelExport").addEventListener("click", () => $("exportDialog").close());
  $("exportForm").addEventListener("input", () => { clearTimeout(state.exportTimer); state.exportTimer = setTimeout(countExport, 250); });
  $("exportForm").addEventListener("submit", downloadExport);
  $("closeCase").addEventListener("click", () => $("caseDialog").close());
  $("cancelCase").addEventListener("click", () => $("caseDialog").close());
  $("caseForm").addEventListener("submit", submitCase);
  $("caseRows").addEventListener("click", (e) => {
    const row = e.target.closest("tr[data-case]");
    if (row) selectCase(row.dataset.case);
  });
  $("caseRows").addEventListener("keydown", (e) => {
    const row = e.target.closest("tr[data-case]");
    if (row && (e.key === "Enter" || e.key === " ")) { e.preventDefault(); selectCase(row.dataset.case); }
  });
  $("cPick").addEventListener("click", (e) => {
    const button = e.target.closest("button[data-step]");
    if (button) startStep(button, button.dataset.step);
  });
  $("btnLogCall").addEventListener("click", logCall);
  $("btnCaseOrder").addEventListener("click", () => {
    if (!state.caseDetail) return;
    showView("orders");
    select(state.caseDetail.case.orderId);
  });
  $("closeReturn").addEventListener("click", () => $("returnDialog").close());
  $("cancelReturn").addEventListener("click", () => $("returnDialog").close());
  $("returnForm").addEventListener("submit", submitReturn);
  $("btnItemReceived").addEventListener("click", () => {
    const id = state.returnId;
    runAction($("btnItemReceived"), "Recording…",
      () => api(`/returns/${encodeURIComponent(id)}/item-received`, { method: "POST" }),
      `Parcel of ${id} received: inspection task created`);
  });
  $("btnAcceptReturn").addEventListener("click", () => inspectReturn(true));
  $("btnRejectReturn").addEventListener("click", () => inspectReturn(false));
  $("rPhotoInput").addEventListener("change", (e) => addPhotos([...e.target.files].slice(0, MAX_PHOTOS)));
  $("btnOpenOrder").addEventListener("click", () => {
    if (!state.returnDetail) return;
    showView("orders");
    select(state.returnDetail.return.orderId);
  });

  $("btnApprove").addEventListener("click", () => decide(true));
  $("btnReject").addEventListener("click", () => decide(false));
  $("btnDeliver").addEventListener("click", () => {
    const id = state.selectedId;
    runAction($("btnDeliver"), "Confirming…",
      () => api(`/orders/${encodeURIComponent(id)}/delivery-confirmed`, { method: "POST" }),
      `Delivery confirmed for ${id}`);
  });
  $("btnCancel").addEventListener("click", () => {
    const id = state.selectedId;
    if (!confirm(`Cancel order ${id}? If the card was already charged, it is refunded.`)) return;
    runAction($("btnCancel"), "Cancelling…",
      () => api(`/orders/${encodeURIComponent(id)}/cancel`, { method: "POST" }),
      `Cancel sent for ${id}`);
  });

  api("/dashboard/config").then((config) => {
    state.config = config;
    $("linkOperate").href = config.operateUrl;
    $("linkTasklist").href = config.tasklistUrl;
    $("webhookUrl").textContent = config.webhookUrl;
  }).catch(() => {});

  refresh();
  setInterval(refresh, REFRESH_MS);
  loadAlertCount();
  setInterval(() => { if (!document.hidden) { if (state.view === "ops") loadAlerts(); else loadAlertCount(); } }, 15000);
  // The heatmap asks Camunda for statistics of every version: refresh it less often, and only while it's shown
  setInterval(() => { if (state.view === "heatmap" && !document.hidden) loadHeatmap(false); }, HEAT_REFRESH_MS);
  $("schedList").addEventListener("click", scheduledClick);
  loadScheduled();
  setInterval(() => { if (state.view === "orders" && !document.hidden) loadScheduled(); }, 15000);
  setInterval(() => { if (state.view === "tasks" && !document.hidden && !document.activeElement.closest("#taskRows")) loadTasks(); }, 10000);
}

document.addEventListener("DOMContentLoaded", init);
