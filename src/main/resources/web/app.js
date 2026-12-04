const STATUS_LABELS = {
  QUEUED: "排队",
  RUNNING: "进行中",
  ABORTED: "中止",
  COMPLETED: "完成",
};

const PHASE_LABELS = {
  WORK: "工作",
  VERIFICATION: "验收",
};

const MODE_LABELS = {
  NORMAL: "普通",
  YOLO: "YOLO",
};

const SOURCE_LABELS = {
  USER: "用户",
  HARNESS: "Harness",
};

const TOOL_STATUS_LABELS = {
  SUCCESS: "成功",
  FAILURE: "失败",
  OUTCOME_UNKNOWN: "结果未知",
  NOT_EXECUTED: "未执行",
};

const TOOL_SOURCE_LABELS = {
  WORKER: "Worker",
  RECONCILIATION: "恢复核对",
  HARNESS: "Harness",
};

const MEMORY_EDIT_LABELS = {
  ADD: "新增",
  UPDATE: "更新",
  REMOVE: "移除",
};

const state = {
  sessions: [],
  tasks: [],
  sessionId: null,
  details: null,
  history: emptyHistory(),
  cursor: 0,
  selectedRunId: null,
  pendingApproval: null,
  reports: [],
  task: null,
  taskLatest: null,
  taskVersion: null,
  taskChanges: [],
  directoryGrants: [],
  directorySelection: null,
  taskLoading: false,
  previews: new Map(),
  eventSource: null,
  reconnectTimer: null,
  reconnectDelay: 1000,
  connection: "idle",
  selectionToken: 0,
  runRefreshToken: 0,
  composerRequest: null,
  followRun: null,
  runSelectionEpoch: 0,
  sendSequence: 0,
  modeRequests: new Map(),
  sending: false,
  previewFrame: null,
  toastTimer: null,
};

class ApiError extends Error {
  constructor(status, code, message) {
    super(message || "请求失败");
    this.status = status;
    this.code = code;
  }
}

function emptyHistory() {
  return { runs: [], messages: [], turns: [], taskWaits: [], verificationRequests: [], verificationResults: [] };
}

function $(selector, root = document) {
  return root.querySelector(selector);
}

function el(tag, options = {}, children = []) {
  const node = document.createElement(tag);
  if (options.className) {
    node.className = options.className;
  }
  if (options.text !== undefined && options.text !== null) {
    node.textContent = String(options.text);
  }
  if (options.title) {
    node.title = options.title;
  }
  if (options.type) {
    node.type = options.type;
  }
  if (options.value !== undefined) {
    node.value = options.value;
  }
  if (options.placeholder !== undefined) {
    node.placeholder = options.placeholder;
  }
  if (options.disabled) {
    node.disabled = true;
  }
  if (options.attrs) {
    for (const [key, value] of Object.entries(options.attrs)) {
      if (value !== undefined && value !== null) {
        node.setAttribute(key, String(value));
      }
    }
  }
  if (options.dataset) {
    for (const [key, value] of Object.entries(options.dataset)) {
      if (value !== undefined && value !== null) {
        node.dataset[key] = String(value);
      }
    }
  }
  if (options.onClick) {
    node.addEventListener("click", options.onClick);
  }
  if (options.onChange) {
    node.addEventListener("change", options.onChange);
  }
  for (const child of children) {
    if (child === null || child === undefined) {
      continue;
    }
    node.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
  return node;
}

function badge(label, className = "neutral") {
  return el("span", { className: `badge ${className}`, text: label });
}

function statusBadge(status) {
  return badge(STATUS_LABELS[status] || status, (status || "").toLowerCase());
}

function phaseBadge(phase) {
  return phase ? badge(PHASE_LABELS[phase] || phase, "neutral") : null;
}

function toolStatusBadge(status) {
  const className = status === "SUCCESS" ? "success" : status === "FAILURE" ? "failure" : "warning";
  return badge(TOOL_STATUS_LABELS[status] || status, className);
}

function shortId(id) {
  if (!id) {
    return "";
  }
  const text = String(id);
  return text.length > 18 ? `${text.slice(0, 15)}…` : text;
}

function workspaceLabel(path) {
  if (!path) {
    return "";
  }
  const parts = String(path).split("/").filter(Boolean);
  return parts.length > 0 ? parts[parts.length - 1] : path;
}

function formatJson(value) {
  try {
    return JSON.stringify(value, null, 2);
  } catch (error) {
    return String(value);
  }
}

function newRequestId() {
  if (globalThis.crypto && typeof globalThis.crypto.randomUUID === "function") {
    return globalThis.crypto.randomUUID();
  }
  return `request-${Date.now()}-${Math.random().toString(16).slice(2)}`;
}

async function request(method, path, body) {
  const headers = { Accept: "application/json" };
  const options = { method, headers, cache: "no-store" };
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
    options.body = JSON.stringify(body);
  }
  let response;
  try {
    response = await fetch(path, options);
  } catch (error) {
    throw new ApiError(0, "network_error", "无法连接本地服务");
  }
  const text = await response.text();
  let payload = null;
  if (text) {
    try {
      payload = JSON.parse(text);
    } catch (error) {
      payload = null;
    }
  }
  if (!response.ok) {
    const error = payload && payload.error ? payload.error : null;
    throw new ApiError(response.status, error ? error.code : "http_error",
      error ? error.message : `请求失败（${response.status}）`);
  }
  return payload;
}

async function safeGet(path) {
  try {
    return await request("GET", path);
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) {
      return null;
    }
    throw error;
  }
}

function showToast(message, kind = "info") {
  const toast = $("#toast");
  toast.textContent = message;
  toast.className = `toast ${kind === "error" ? "error" : kind === "success" ? "success" : ""}`;
  if (state.toastTimer) {
    clearTimeout(state.toastTimer);
  }
  state.toastTimer = setTimeout(() => {
    toast.classList.add("hidden");
  }, 4200);
}

function showError(error) {
  const message = error instanceof Error ? error.message : String(error);
  showToast(message, "error");
}

async function loadSessions() {
  try {
    state.sessions = await request("GET", "/sessions");
  } catch (error) {
    state.sessions = [];
    showError(error);
  }
  renderSidebar();
}

function isCurrentSelection(token, sessionId) {
  return token === state.selectionToken && sessionId === state.sessionId;
}

async function selectSession(sessionId) {
  if (!sessionId) {
    return;
  }
  const token = ++state.selectionToken;
  stopUpdates();
  state.sessionId = sessionId;
  state.details = null;
  state.history = emptyHistory();
  state.cursor = 0;
  state.selectedRunId = null;
  state.pendingApproval = null;
  state.reports = [];
  state.task = null;
  state.taskLatest = null;
  state.taskVersion = null;
  state.taskChanges = [];
  state.composerRequest = null;
  state.followRun = null;
  state.sending = false;
  state.runRefreshToken++;
  clearPreviews();
  renderAll();
  try {
    const details = await request("GET", `/sessions/${encodeURIComponent(sessionId)}`);
    if (token !== state.selectionToken) {
      return;
    }
    state.details = details;
    history.replaceState(null, "", `#${encodeURIComponent(sessionId)}`);
    const applied = await loadSnapshotAndSubscribe(token, sessionId);
    if (!applied || !isCurrentSelection(token, sessionId)) {
      return;
    }
    await loadTaskPanel();
  } catch (error) {
    if (token === state.selectionToken) {
      state.connection = error instanceof ApiError && error.status === 404 ? "error" : "idle";
      renderAll();
      showError(error);
    }
  }
}

async function loadSnapshotAndSubscribe(token = state.selectionToken, sessionId = state.sessionId) {
  if (!sessionId || !isCurrentSelection(token, sessionId)) {
    return false;
  }
  const preferredRun = state.selectedRunId;
  closeEventSource();
  const snapshot = await request("GET", `/sessions/${encodeURIComponent(sessionId)}/snapshot`);
  if (!isCurrentSelection(token, sessionId)) {
    return false;
  }
  state.history = { ...emptyHistory(), ...snapshot.history };
  state.cursor = snapshot.cursor.commitPosition;
  const follow = state.followRun;
  if (follow && follow.sessionId === sessionId && findRun(follow.runId)) {
    state.selectedRunId = follow.runId;
    state.followRun = null;
  } else {
    state.selectedRunId = preferredRun && findRun(preferredRun)
      ? preferredRun : snapshot.latestRun?.runId ?? null;
  }
  ensureSelectedRun();
  state.pendingApproval = null;
  state.reports = [];
  clearPreviews();
  renderAll();
  await refreshSelectedRunRelated(token, sessionId);
  if (!isCurrentSelection(token, sessionId)) {
    return false;
  }
  openUpdates(token, sessionId);
  return true;
}

/**
 * 为当前连接加载最新 Session 详情。
 *
 * @param token 选择令牌
 * @param sessionId 会话 ID
 * @return 仍是当前选择并已应用时为 true
 */
async function loadSessionDetailsFor(token, sessionId) {
  const details = await request("GET", `/sessions/${encodeURIComponent(sessionId)}`);
  if (!isCurrentSelection(token, sessionId)) {
    return false;
  }
  state.details = details;
  renderHeader();
  return true;
}

function openUpdates(token = state.selectionToken, sessionId = state.sessionId) {
  if (!sessionId || !isCurrentSelection(token, sessionId)) {
    return;
  }
  closeEventSource();
  const source = new EventSource(
    `/sessions/${encodeURIComponent(sessionId)}/updates?after=${state.cursor}`);
  state.eventSource = source;
  state.connection = "connecting";
  renderConnection();
  const current = () => isCurrentSelection(token, sessionId) && state.eventSource === source;
  source.onopen = () => {
    if (!current()) {
      return;
    }
    state.connection = "connected";
    state.reconnectDelay = 1000;
    renderConnection();
  };
  source.addEventListener("committed", (event) => {
    if (!current()) {
      return;
    }
    try {
      applyCommitted(JSON.parse(event.data));
    } catch (error) {
      showError(error);
    }
  });
  source.addEventListener("preview", (event) => {
    if (!current()) {
      return;
    }
    try {
      applyPreview(JSON.parse(event.data));
    } catch (error) {
      showError(error);
    }
  });
  source.addEventListener("error", (event) => {
    if (!current()) {
      return;
    }
    if (event && event.data) {
      try {
        const payload = JSON.parse(event.data);
        if (payload.error) {
          showToast(payload.error.message, "error");
        }
      } catch (error) {
        // 连接错误没有 data，交给重连处理。
      }
    }
    handleDisconnect(source, token, sessionId);
  });
}

function closeEventSource() {
  if (state.eventSource) {
    state.eventSource.close();
    state.eventSource = null;
  }
}

function stopUpdates() {
  closeEventSource();
  if (state.reconnectTimer) {
    clearTimeout(state.reconnectTimer);
    state.reconnectTimer = null;
  }
  state.connection = "idle";
}

function handleDisconnect(source, token, sessionId) {
  if (!isCurrentSelection(token, sessionId) || state.eventSource !== source) {
    return;
  }
  closeEventSource();
  clearPreviews();
  state.connection = "reconnecting";
  renderConnection();
  renderPreviews();
  scheduleReconnect(token, sessionId);
}

function scheduleReconnect(token, sessionId) {
  if (state.reconnectTimer || !isCurrentSelection(token, sessionId)) {
    return;
  }
  const delay = state.reconnectDelay;
  state.reconnectTimer = setTimeout(async () => {
    state.reconnectTimer = null;
    if (!isCurrentSelection(token, sessionId)) {
      return;
    }
    try {
      if (!await loadSessionDetailsFor(token, sessionId)) {
        return;
      }
      if (!await loadSnapshotAndSubscribe(token, sessionId)) {
        return;
      }
      await loadTaskPanel();
      if (!isCurrentSelection(token, sessionId)) {
        return;
      }
      state.reconnectDelay = 1000;
    } catch (error) {
      if (!isCurrentSelection(token, sessionId)) {
        return;
      }
      state.reconnectDelay = Math.min(state.reconnectDelay * 2, 5000);
      if (error instanceof ApiError && error.status === 404) {
        state.connection = "error";
        renderConnection();
        showError(error);
        return;
      }
      showError(error);
      scheduleReconnect(token, sessionId);
    }
  }, delay);
}

function applyCommitted(event) {
  if (!event || !event.cursor) {
    return;
  }
  if (event.cursor.commitPosition <= state.cursor) {
    return;
  }
  mergeChanges(event.changes || { runs: [], messages: [], turns: [] });
  state.cursor = event.cursor.commitPosition;
  removeCommittedPreviews(event.changes?.turns || []);
  const follow = state.followRun;
  if (follow && follow.sessionId === state.sessionId && findRun(follow.runId)) {
    state.selectedRunId = follow.runId;
    state.followRun = null;
  }
  ensureSelectedRun();
  renderAll();
  if ((event.changes?.runs || []).length > 0) {
    refreshSelectedRunRelated();
  }
}

function mergeChanges(changes) {
  const runs = new Map(state.history.runs.map((run) => [run.runId, run]));
  for (const run of changes.runs || []) {
    runs.set(run.runId, run);
  }
  state.history.runs = [...runs.values()].sort((left, right) => left.number - right.number);

  const messages = new Map(state.history.messages.map((message) => [message.message.messageId, message]));
  for (const message of changes.messages || []) {
    messages.set(message.message.messageId, message);
  }
  state.history.messages = [...messages.values()]
    .sort((left, right) => left.message.number - right.message.number);

  const turns = new Map(state.history.turns.map((turn) => [turn.requestId, turn]));
  for (const incoming of changes.turns || []) {
    const existing = turns.get(incoming.requestId);
    if (!existing) {
      turns.set(incoming.requestId, incoming);
      continue;
    }
    const merged = { ...existing, ...incoming };
    if (!incoming.reply) {
      merged.reply = existing.reply;
    }
    if (!incoming.results || incoming.results.length === 0) {
      merged.results = existing.results;
    }
    turns.set(incoming.requestId, merged);
  }
  const runOrder = new Map(state.history.runs.map((run) => [run.runId, run.number]));
  state.history.turns = [...turns.values()].sort((left, right) => {
    const leftRun = runOrder.get(left.runId) || 0;
    const rightRun = runOrder.get(right.runId) || 0;
    return leftRun - rightRun || left.turnNumber - right.turnNumber;
  });
  state.history.taskWaits = mergeRunTimelineEvents(state.history.taskWaits, changes.taskWaits, "id");
  state.history.verificationRequests = mergeRunTimelineEvents(
    state.history.verificationRequests, changes.verificationRequests, "verificationId");
  state.history.verificationResults = mergeRunTimelineEvents(
    state.history.verificationResults, changes.verificationResults, "verificationId");
}

function mergeRunTimelineEvents(current, changes = [], idField) {
  const byId = new Map(current.map((record) => [record[idField], record]));
  for (const record of changes) {
    byId.set(record[idField], record);
  }
  return [...byId.values()];
}

function removeCommittedPreviews(turns) {
  for (const turn of turns) {
    if (turn.reply) {
      state.previews.delete(previewKey(turn.runId, turn.requestId));
    }
  }
}

function applyPreview(event) {
  if (!event) {
    return;
  }
  const key = previewKey(event.runId, event.modelRequestId);
  let preview = state.previews.get(key);
  if (!preview || preview.attemptNumber < event.attemptNumber) {
    preview = {
      runId: event.runId,
      verificationId: event.verificationId || null,
      modelRequestId: event.modelRequestId,
      attemptNumber: event.attemptNumber,
      text: "",
      toolCalls: new Map(),
    };
  } else if (preview.attemptNumber > event.attemptNumber) {
    return;
  }
  const update = event.update || {};
  if (update.kind === "text_delta") {
    preview.text += update.text || "";
  } else if (update.kind === "tool_arguments_delta") {
    const current = preview.toolCalls.get(update.providerCallId) || {
      toolName: update.toolName,
      fragment: "",
    };
    current.toolName = update.toolName || current.toolName;
    current.fragment += update.fragment || "";
    preview.toolCalls.set(update.providerCallId, current);
  }
  state.previews.set(key, preview);
  schedulePreviewRender();
}

function previewKey(runId, requestId) {
  return `${runId}::${requestId}`;
}

function schedulePreviewRender() {
  if (state.previewFrame) {
    return;
  }
  state.previewFrame = requestAnimationFrame(() => {
    state.previewFrame = null;
    renderPreviews();
  });
}

function clearPreviews() {
  state.previews.clear();
  if (state.previewFrame) {
    cancelAnimationFrame(state.previewFrame);
    state.previewFrame = null;
  }
  renderPreviews();
}

function findRun(runId) {
  return state.history.runs.find((run) => run.runId === runId) || null;
}

function latestRun() {
  if (state.history.runs.length === 0) {
    return null;
  }
  return state.history.runs[state.history.runs.length - 1];
}

function selectedRun() {
  return state.selectedRunId ? findRun(state.selectedRunId) : latestRun();
}

function ensureSelectedRun() {
  if (state.selectedRunId && findRun(state.selectedRunId)) {
    return;
  }
  state.selectedRunId = latestRun()?.runId ?? null;
}

function hasUnfinishedRun() {
  return state.history.runs.some((run) => run.status === "QUEUED" || run.status === "RUNNING");
}

function runOfRequest() {
  const map = new Map();
  for (const turn of state.history.turns) {
    map.set(turn.requestId, turn.runId);
  }
  return map;
}

async function selectRun(runId) {
  state.runSelectionEpoch += 1;
  state.followRun = null;
  state.selectedRunId = runId;
  renderHistory();
  renderHeader();
  renderInspector();
  await refreshSelectedRunRelated();
}

async function refreshSelectedRunRelated(selectionToken = state.selectionToken,
    selectionSessionId = state.sessionId) {
  if (!isCurrentSelection(selectionToken, selectionSessionId)) {
    return;
  }
  const run = selectedRun();
  const token = ++state.runRefreshToken;
  if (!run) {
    state.pendingApproval = null;
    state.reports = [];
    renderInspector();
    return;
  }
  const runId = encodeURIComponent(run.runId);
  try {
    const [approval, reports] = await Promise.all([
      safeGet(`/runs/${runId}/approvals/pending`),
      safeGet(`/runs/${runId}/verification-reports`),
    ]);
    if (token !== state.runRefreshToken || state.sessionId !== selectionSessionId
        || selectionToken !== state.selectionToken || state.selectedRunId !== run.runId) {
      return;
    }
    state.pendingApproval = approval;
    state.reports = Array.isArray(reports) ? reports : [];
    renderInspector();
  } catch (error) {
    if (token === state.runRefreshToken && isCurrentSelection(selectionToken, selectionSessionId)) {
      showError(error);
    }
  }
}

async function loadTaskPanel() {
  const details = state.details;
  if (!details) {
    state.task = null;
    state.taskLatest = null;
    state.taskVersion = null;
    state.taskChanges = [];
    renderInspector();
    return;
  }
  const taskId = details.session.taskId;
  const token = state.selectionToken;
  state.taskLoading = true;
  renderInspector();
  try {
    const [latest, changes, grants] = await Promise.all([
      request("GET", `/tasks/${encodeURIComponent(taskId)}`),
      request("GET", `/tasks/${encodeURIComponent(taskId)}/changes`),
      request("GET", `/tasks/${encodeURIComponent(taskId)}/directory-grants`),
    ]);
    if (token !== state.selectionToken || state.details?.session.taskId !== taskId) {
      return;
    }
    state.directoryGrants = grants;
    state.taskLatest = latest;
    state.task = latest;
    state.taskVersion = latest.version;
    state.taskChanges = Array.isArray(changes) ? changes : [];
  } catch (error) {
    if (token === state.selectionToken) {
      showError(error);
      state.task = null;
      state.taskLatest = null;
      state.taskVersion = null;
      state.taskChanges = [];
    }
  } finally {
    if (token === state.selectionToken) {
      state.taskLoading = false;
      renderInspector();
    }
  }
}

async function loadTaskVersion(version) {
  if (!state.taskLatest) {
    return;
  }
  if (version === state.taskLatest.version) {
    state.task = state.taskLatest;
    state.taskVersion = version;
    renderInspector();
    return;
  }
  try {
    const task = await request("GET",
      `/tasks/${encodeURIComponent(state.taskLatest.taskId)}/versions/${version}`);
    state.task = task;
    state.taskVersion = version;
    renderInspector();
  } catch (error) {
    showError(error);
  }
}

async function toggleMode() {
  if (!state.details || hasUnfinishedRun()) {
    return;
  }
  const sessionId = state.sessionId;
  if (state.modeRequests.has(sessionId)) {
    return;
  }
  const selectionToken = state.selectionToken;
  const target = state.details.mode === "YOLO" ? "NORMAL" : "YOLO";
  state.modeRequests.set(sessionId, { selectionToken, target });
  renderHeader();
  try {
    const result = await request("PUT", `/sessions/${encodeURIComponent(sessionId)}/mode`,
      { mode: target });
    if (state.sessionId !== sessionId) {
      return;
    }
    if (state.selectionToken === selectionToken) {
      state.details = { ...state.details, mode: result.mode };
      renderHeader();
      showToast(`已切换为${MODE_LABELS[result.mode] || result.mode}模式`, "success");
      return;
    }
    // 用户切走再回到同一 Session：当前页面读到的是写入前状态，按当前选择重新查询。
    try {
      await loadSessionDetailsFor(state.selectionToken, sessionId);
    } catch (refreshError) {
      if (state.sessionId === sessionId) {
        showError(refreshError);
      }
    }
  } catch (error) {
    if (state.sessionId !== sessionId) {
      return;
    }
    showError(error);
    if (error instanceof ApiError && error.status === 409) {
      try {
        await loadSessionDetailsFor(state.selectionToken, sessionId);
      } catch (refreshError) {
        if (state.sessionId === sessionId) {
          showError(refreshError);
        }
      }
    }
  } finally {
    state.modeRequests.delete(sessionId);
    renderHeader();
  }
}

async function abortSelectedRun() {
  const run = selectedRun();
  if (!run || (run.status !== "QUEUED" && run.status !== "RUNNING")) {
    return;
  }
  if (!window.confirm(`确认取消 run ${run.runId}？`)) {
    return;
  }
  try {
    await request("POST", `/runs/${encodeURIComponent(run.runId)}/abort`, { reason: "用户取消" });
    showToast("已登记取消意图", "success");
  } catch (error) {
    showError(error);
    await refreshSelectedRunRelated();
  }
}

async function decideApproval(decision, directoryChoice) {
  if (!state.pendingApproval) {
    return;
  }
  const approval = state.pendingApproval;
  try {
    await request("POST", `/tool-calls/${encodeURIComponent(approval.toolCallId)}/decision`,
      { decision, directoryChoice });
    state.pendingApproval = null;
    state.directorySelection = null;
    if (directoryChoice?.endsWith("_TASK")) await loadTaskPanel();
    showToast(decision === "APPROVED" ? "已批准原调用" : "已拒绝原调用", "success");
    renderInspector();
    await refreshSelectedRunRelated();
  } catch (error) {
    showError(error);
    await refreshSelectedRunRelated();
  }
}

async function sendMessage(event) {
  event.preventDefault();
  if (!state.sessionId || state.sending) {
    return;
  }
  const selectionToken = state.selectionToken;
  const sessionId = state.sessionId;
  const runSelectionEpoch = state.runSelectionEpoch;
  const input = $("#composer-input");
  const body = input.value;
  if (!body.trim()) {
    return;
  }
  let pending = state.composerRequest;
  if (!pending || pending.body !== body || pending.sessionId !== sessionId) {
    pending = { requestId: newRequestId(), body, sessionId };
  }
  const sendSequence = ++state.sendSequence;
  state.composerRequest = pending;
  state.sending = true;
  renderComposer();
  const isCurrentSend = () => state.sendSequence === sendSequence
    && isCurrentSelection(selectionToken, sessionId);
  try {
    const receipt = await request("POST", `/sessions/${encodeURIComponent(sessionId)}/messages`,
      { requestId: pending.requestId, body: pending.body });
    if (!isCurrentSend()) {
      return;
    }
    state.composerRequest = null;
    input.value = "";
    if (runSelectionEpoch === state.runSelectionEpoch) {
      state.followRun = { sessionId, runId: receipt.runId };
      if (findRun(receipt.runId)) {
        state.selectedRunId = receipt.runId;
        state.followRun = null;
        renderAll();
        await refreshSelectedRunRelated();
      }
    }
    showToast("消息已受理", "success");
  } catch (error) {
    if (!isCurrentSend()) {
      return;
    }
    if (error instanceof ApiError && error.status === 409) {
      state.composerRequest = null;
    }
    showError(error);
  } finally {
    if (isCurrentSend()) {
      state.sending = false;
      renderComposer();
    }
  }
}

async function openSessionDialog() {
  const dialog = $("#session-dialog");
  const error = $("#session-form-error");
  error.textContent = "";
  $("#workspace-input").value = "";
  $("#new-task-goal").value = "";
  $("#new-task-constraints").value = "";
  $("#task-source-existing").checked = true;
  $("#task-source-new").checked = false;
  syncTaskSourceFields();
  try {
    state.tasks = await request("GET", "/tasks");
  } catch (requestError) {
    state.tasks = [];
    showError(requestError);
  }
  const select = $("#existing-task-select");
  select.replaceChildren();
  for (const task of state.tasks) {
    select.append(el("option", {
      value: task.taskId,
      text: `${task.goal} · ${task.taskId} · v${task.version}`,
    }));
  }
  if (state.tasks.length === 0) {
    $("#task-source-existing").disabled = true;
    $("#task-source-new").checked = true;
  } else {
    $("#task-source-existing").disabled = false;
  }
  syncTaskSourceFields();
  dialog.showModal();
}

function closeSessionDialog() {
  const dialog = $("#session-dialog");
  if (dialog.open) {
    dialog.close();
  }
}

function syncTaskSourceFields() {
  const existing = $("#task-source-existing").checked;
  $("#existing-task-select").disabled = !existing;
  $("#new-task-goal").disabled = existing;
  $("#new-task-constraints").disabled = existing;
  $("#new-task-fields").classList.toggle("disabled", existing);
}

async function createSession(event) {
  event.preventDefault();
  const error = $("#session-form-error");
  error.textContent = "";
  const workspace = $("#workspace-input").value.trim();
  if (!workspace.startsWith("/")) {
    error.textContent = "Workspace 必须是服务端的绝对路径";
    return;
  }
  const source = document.querySelector('input[name="task-source"]:checked').value;
  const body = { workspace };
  if (source === "existing") {
    const taskId = $("#existing-task-select").value;
    if (!taskId) {
      error.textContent = "请选择已有 Task";
      return;
    }
    body.existingTaskId = taskId;
  } else {
    const goal = $("#new-task-goal").value.trim();
    if (!goal) {
      error.textContent = "新 Task 的共享目标不能为空";
      return;
    }
    const constraints = $("#new-task-constraints").value
      .split("\n").map((line) => line.trim()).filter(Boolean);
    body.newTask = { goal, constraints };
  }
  const button = $("#create-session");
  button.disabled = true;
  try {
    const created = await request("POST", "/sessions", body);
    closeSessionDialog();
    await loadSessions();
    await selectSession(created.sessionId);
    showToast("Session 已创建", "success");
  } catch (requestError) {
    error.textContent = requestError.message;
  } finally {
    button.disabled = false;
  }
}

function openTaskEditDialog() {
  if (!state.taskLatest) {
    showToast("Task 尚未加载", "error");
    return;
  }
  $("#task-goal-input").value = state.taskLatest.definition.goal;
  $("#task-constraints-input").value = (state.taskLatest.definition.constraints || []).join("\n");
  $("#task-edit-error").textContent = "";
  $("#task-edit-dialog").showModal();
}

function closeTaskEditDialog() {
  const dialog = $("#task-edit-dialog");
  if (dialog.open) {
    dialog.close();
  }
}

async function saveTaskEdit(event) {
  event.preventDefault();
  if (!state.taskLatest) {
    return;
  }
  const error = $("#task-edit-error");
  error.textContent = "";
  const goal = $("#task-goal-input").value.trim();
  if (!goal) {
    error.textContent = "共享目标不能为空";
    return;
  }
  const constraints = $("#task-constraints-input").value
    .split("\n").map((line) => line.trim()).filter(Boolean);
  const button = $("#save-task-edit");
  button.disabled = true;
  try {
    const updated = await request("PUT", `/tasks/${encodeURIComponent(state.taskLatest.taskId)}`,
      { goal, constraints });
    state.taskLatest = updated;
    state.task = updated;
    state.taskVersion = updated.version;
    state.taskChanges = await request("GET",
      `/tasks/${encodeURIComponent(updated.taskId)}/changes`);
    closeTaskEditDialog();
    renderInspector();
    showToast("Task 已发布新版本", "success");
  } catch (requestError) {
    error.textContent = requestError.message;
  } finally {
    button.disabled = false;
  }
}

function renderAll() {
  renderSidebar();
  renderHeader();
  renderHistory();
  renderPreviews();
  renderInspector();
  renderConnection();
  renderComposer();
}

function renderSidebar() {
  const list = $("#session-list");
  list.replaceChildren();
  if (state.sessions.length === 0) {
    list.append(el("p", { className: "muted small", text: "还没有 Session。" }));
    return;
  }
  for (const session of state.sessions) {
    const active = session.sessionId === state.sessionId;
    const button = el("button", {
      className: `session-item${active ? " active" : ""}`,
      type: "button",
      dataset: { testid: "session-item", sessionId: session.sessionId },
      onClick: () => selectSession(session.sessionId),
    }, [
      el("div", { className: "session-item-title", text: session.sessionId }),
      el("div", {
        className: "session-item-meta",
        text: `${workspaceLabel(session.workspace)} · ${session.taskId}`,
        title: session.workspace,
      }),
    ]);
    list.append(button);
  }
}

function inspectorIsNarrow() {
  return window.matchMedia("(max-width: 1100px)").matches;
}

function inspectorIsOpen() {
  if (inspectorIsNarrow()) {
    return document.body.classList.contains("inspector-open");
  }
  return !document.body.classList.contains("inspector-collapsed");
}

function toggleInspector() {
  if (inspectorIsNarrow()) {
    document.body.classList.toggle("inspector-open");
  } else {
    document.body.classList.toggle("inspector-collapsed");
  }
  renderHeader();
}

function closeInspector() {
  if (inspectorIsNarrow()) {
    document.body.classList.remove("inspector-open");
  } else {
    document.body.classList.add("inspector-collapsed");
  }
  renderHeader();
}

function renderHeader() {
  const title = $("#session-title");
  const meta = $("#session-meta");
  const actions = $("#header-actions");
  meta.replaceChildren();
  actions.replaceChildren();
  if (!state.details) {
    title.textContent = "选择或新建 Session";
    meta.append(el("span", { className: "muted", text: "本地服务只在 127.0.0.1 监听。" }));
    state.composerRequest = null;
    return;
  }
  title.textContent = state.details.session.sessionId;
  meta.append(
    el("div", { text: state.details.session.workspace, title: state.details.session.workspace }),
    el("div", { text: `Task：${state.details.session.taskId}` }),
  );
  const run = selectedRun();
  if (run) {
    const statusLine = el("div", { className: "summary-line" }, [
      statusBadge(run.status),
      phaseBadge(run.phase),
      el("span", { className: "muted small", text: run.runId }),
    ]);
    meta.append(statusLine);
  } else {
    meta.append(el("div", { className: "muted small", text: "还没有 run" }));
  }

  const busy = hasUnfinishedRun();
  const modeSwitching = state.modeRequests.has(state.details.session.sessionId);
  actions.append(el("button", {
    type: "button",
    className: "secondary-button",
    text: modeSwitching ? "切换中…" : `模式：${MODE_LABELS[state.details.mode] || state.details.mode}`,
    title: modeSwitching ? "模式切换正在等待服务端响应"
        : busy ? "Session 仍有排队或进行中的 run，不能切换模式" : "切换普通 / YOLO 模式",
    disabled: busy || modeSwitching,
    dataset: { testid: "mode-toggle" },
    onClick: toggleMode,
  }));
  if (run && (run.status === "QUEUED" || run.status === "RUNNING")) {
    actions.append(el("button", {
      type: "button",
      className: "danger-button",
      text: "取消 run",
      dataset: { testid: "abort-run" },
      onClick: abortSelectedRun,
    }));
  }
  const inspectorOpen = inspectorIsOpen();
  actions.append(el("button", {
    type: "button",
    className: "secondary-button",
    text: inspectorOpen ? "收起详情" : "详情",
    title: inspectorOpen ? "收起右侧详情面板" : "展开右侧详情面板",
    dataset: { testid: "toggle-inspector" },
    attrs: { "aria-expanded": String(inspectorOpen), "aria-controls": "inspector" },
    onClick: toggleInspector,
  }));
}

function renderHistory() {
  const container = $("#history");
  const scrollTop = container.scrollTop;
  const nearBottom = container.scrollHeight - container.scrollTop - container.clientHeight < 80;
  container.replaceChildren();
  if (state.history.runs.length === 0 && state.history.messages.length === 0) {
    container.append(el("div", { className: "empty-state" }, [
      el("p", { text: state.sessionId ? "这个 Session 还没有记录。" : "从左侧选择或创建一个 Session。" }),
      el("p", { className: "small", text: "消息、模型回复、工具批次和验收报告会按提交顺序显示在这里。" }),
    ]));
    return;
  }
  const requests = runOfRequest();
  for (const run of state.history.runs) {
    const section = el("section", {
      className: `run-section${run.runId === state.selectedRunId ? " selected" : ""}`,
      dataset: { runId: run.runId },
    });
    const header = el("button", {
      type: "button",
      className: "run-header",
      dataset: { testid: "run-header", runId: run.runId },
      onClick: () => selectRun(run.runId),
    }, [
      el("span", { className: "run-number", text: `run ${run.number}` }),
      statusBadge(run.status),
      phaseBadge(run.phase),
      run.reason ? el("span", { className: "reason small", text: run.reason }) : null,
      el("span", { className: "muted small", text: run.runId }),
    ]);
    section.append(header);
    const timeline = el("div", { className: "run-timeline" });
    const items = [];
    for (const evidence of state.history.messages) {
      const message = evidence.message;
      const displayRun = message.includedModelRequestId
        ? (requests.get(message.includedModelRequestId) || message.originalRunId)
        : message.originalRunId;
      if (displayRun === run.runId) {
        items.push({ sequence: evidence.sequence, kind: "message", value: evidence });
      }
    }
    for (const turn of state.history.turns) {
      if (turn.runId === run.runId && !turn.verificationId) {
        items.push({
          sequence: turn.reply ? turn.reply.sequence : Number.MAX_SAFE_INTEGER,
          kind: "turn",
          value: turn,
        });
      }
    }
    items.sort((left, right) => left.sequence - right.sequence
      || (left.kind === "message" ? -1 : 1));
    renderRunTimeline(timeline, items, run, requests);
    section.append(timeline);
    container.append(section);
  }
  if (nearBottom) {
    container.scrollTop = container.scrollHeight;
  } else {
    container.scrollTop = scrollTop;
  }
}

function renderRunTimeline(timeline, items, run, requests) {
  const waits = new Map(state.history.taskWaits.filter((wait) => wait.runId === run.runId)
    .map((wait) => [wait.id, wait]));
  const verifications = new Map(state.history.verificationRequests.filter((entry) => entry.runId === run.runId)
    .map((entry) => [entry.executorFinalReplyId, entry]));
  const results = new Map(state.history.verificationResults.filter((entry) => entry.runId === run.runId)
    .map((entry) => [entry.verificationId, entry]));
  const appendVerification = (entry) => {
    timeline.append(renderVerificationRequest(entry));
    verifications.delete(entry.executorFinalReplyId);
    const result = results.get(entry.verificationId);
    if (result) {
      timeline.append(renderVerificationResult(result));
      results.delete(entry.verificationId);
    }
  };

  for (const item of items) {
    if (item.kind === "message") {
      timeline.append(renderMessage(item.value, run, requests));
      continue;
    }
    const turn = item.value;
    for (const wait of waits.values()) {
      if (wait.turnNumber === turn.turnNumber) {
        timeline.append(renderTaskWait(wait));
        waits.delete(wait.id);
      }
    }
    timeline.append(renderTurn(turn));
    const verification = verifications.get(turn.reply?.reply.replyId);
    if (verification) {
      appendVerification(verification);
    }
  }
  for (const wait of waits.values()) {
    timeline.append(renderTaskWait(wait));
  }
  for (const verification of verifications.values()) {
    appendVerification(verification);
  }
  for (const result of results.values()) {
    timeline.append(renderVerificationResult(result));
  }
}

function renderTaskWait(wait) {
  const outcomes = {
    ROUND_FINISHED: "维护轮结束",
    TIMED_OUT: "等待超时",
    SKIPPED: "跳过等待",
    FAILED: "维护或读取失败",
    INTERRUPTED: "等待被中断",
  };
  const triggers = {
    INITIAL_CONTEXT_LOAD: "首次装入上下文",
    CONTEXT_RELOAD: "重新装入上下文",
    AFTER_COMPACTION: "压缩后刷新",
  };
  const version = wait.taskVersionUsed == null ? "" : ` · 采用 Task v${wait.taskVersionUsed}`;
  return el("div", { className: "muted small", dataset: { testid: "task-context-wait", waitId: wait.id },
    text: `turn ${wait.turnNumber} · ${triggers[wait.trigger]} · 等待 ${wait.waitedMs / 1000}s / ${wait.waitLimitMs / 1000}s · ${outcomes[wait.outcome]}${version}` });
}

function renderVerificationRequest(entry) {
  return el("div", {
    className: "muted small",
    dataset: { testid: "verification-requested", verificationId: entry.verificationId },
    text: `已送验 · ${entry.goalMessageId} · ${entry.deliveryGoal}`,
  });
}

function renderVerificationResult(entry) {
  return el("div", {
    className: "muted small",
    dataset: { testid: "verification-result", verificationId: entry.verificationId },
    text: `验收${entry.passed ? "通过" : "未通过"}${entry.superseded ? "（已归档）" : ""} · ${entry.summary}`,
  });
}

function renderMessage(evidence, run, requests) {
  const message = evidence.message;
  const header = el("div", { className: "message-header" }, [
    el("span", {
      className: "message-author",
      text: `${SOURCE_LABELS[message.source] || message.source} · 消息 ${message.number}`,
    }),
    el("span", { className: "muted small mono", text: shortId(message.messageId) }),
  ]);
  const badges = [];
  if (message.originalRunId !== run.runId) {
    badges.push(badge(`原 run ${shortId(message.originalRunId)}`, "neutral"));
  }
  if (!message.includedModelRequestId) {
    badges.push(badge("未纳入模型请求", "warning"));
  } else if (requests.get(message.includedModelRequestId) !== run.runId) {
    badges.push(badge(`纳入 ${shortId(message.includedModelRequestId)}`, "neutral"));
  }
  if (badges.length > 0) {
    header.append(el("div", { className: "summary-line" }, badges));
  }
  const wrapper = el("article", {
    className: `message ${message.source === "USER" ? "user" : "harness"}`,
    dataset: {
      testid: "message",
      messageId: message.messageId,
      unprocessed: message.includedModelRequestId ? "false" : "true",
    },
  }, [
    header,
    el("div", { className: "message-body", text: message.body, dataset: { testid: "message-body" } }),
    el("div", { className: "muted small", text: `证据序号 ${evidence.sequence}` }),
  ]);
  return wrapper;
}

function renderTurn(turn) {
  const header = el("div", { className: "turn-header" }, [
    el("span", { className: "turn-title", text: `turn ${turn.turnNumber}` }),
    el("span", { className: "muted small mono", text: turn.requestId }),
    badge(turn.reply ? "回复已提交" : "等待回复", turn.reply ? "success" : "warning"),
  ]);
  const wrapper = el("article", {
    className: `turn${turn.reply ? "" : " pending"}`,
    dataset: { testid: "turn", requestId: turn.requestId },
  }, [header]);
  if (!turn.reply) {
    wrapper.append(el("p", { className: "muted small", text: "模型请求已提交，等待完整回复。" }));
    return wrapper;
  }
  const results = new Map();
  for (const evidence of turn.results || []) {
    results.set(evidence.result.toolCallId, evidence);
  }
  const usedResults = new Set();
  for (const block of turn.reply.reply.blocks || []) {
    if (block.type === "text") {
      wrapper.append(el("div", { className: "block-text", text: block.text }));
    } else if (block.type === "thinking") {
      wrapper.append(el("div", { className: "block-thinking", text: "思考过程（已隐藏）" }));
    } else if (block.type === "tool_call") {
      const evidence = results.get(block.toolCallId);
      if (evidence) {
        usedResults.add(block.toolCallId);
      }
      wrapper.append(renderToolCall(block, evidence));
    } else if (block.type === "tool_result_content") {
      wrapper.append(el("div", { className: "block-text", text: block.content }));
    }
  }
  for (const evidence of turn.results || []) {
    if (!usedResults.has(evidence.result.toolCallId)) {
      wrapper.append(renderToolResult(evidence));
    }
  }
  wrapper.append(el("div", { className: "muted small", text: `回复证据序号 ${turn.reply.sequence}` }));
  return wrapper;
}

function renderToolCall(block, resultEvidence) {
  const call = el("div", {
    className: "tool-call",
    dataset: { testid: "tool-call", toolCallId: block.toolCallId },
  }, [
    el("div", { className: "tool-call-header" }, [
      el("span", { className: "tool-name", text: block.name }),
      el("span", { className: "muted small mono", text: block.toolCallId }),
    ]),
    truncatedPre(formatJson(block.arguments), 1600),
  ]);
  if (resultEvidence) {
    call.append(renderToolResult(resultEvidence));
  } else {
    call.append(el("div", { className: "muted small", text: "尚无工具结果" }));
  }
  return call;
}

function renderToolResult(evidence) {
  const result = evidence.result;
  const header = el("div", { className: "summary-line" }, [
    toolStatusBadge(result.status),
    el("span", { className: "muted small", text: `${TOOL_SOURCE_LABELS[result.source] || result.source}` }),
    el("span", { className: "muted small", text: `证据序号 ${evidence.sequence}` }),
  ]);
  if (Number.isInteger(result.exitCode)) {
    header.append(el("span", { className: "muted small", text: `退出码 ${result.exitCode}` }));
  }
  const wrapper = el("div", {
    className: "tool-result",
    dataset: { testid: "tool-result", toolCallId: result.toolCallId },
  }, [header, truncatedPre(result.output, 2400)]);
  if (result.evidence) {
    wrapper.append(el("div", { className: "muted small", text: `核对依据：${result.evidence}` }));
  }
  return wrapper;
}

function truncatedPre(text, limit) {
  const value = text === null || text === undefined ? "" : String(text);
  if (value.length <= limit) {
    return el("pre", { text: value });
  }
  const short = value.slice(0, limit);
  return el("div", {}, [
    el("pre", { text: `${short}\n…` }),
    el("details", {}, [
      el("summary", { text: `展开其余 ${value.length - limit} 个字符` }),
      el("pre", { text: value }),
    ]),
  ]);
}

function renderPreviews() {
  const container = $("#live-previews");
  const replied = new Set();
  for (const turn of state.history.turns) {
    if (turn.reply) {
      replied.add(previewKey(turn.runId, turn.requestId));
    }
  }
  for (const key of [...state.previews.keys()]) {
    if (replied.has(key)) {
      state.previews.delete(key);
    }
  }
  container.replaceChildren();
  if (state.previews.size === 0) {
    container.classList.add("hidden");
    return;
  }
  container.classList.remove("hidden");
  const previews = [...state.previews.values()].sort((left, right) => {
    const leftRun = findRun(left.runId)?.number || 0;
    const rightRun = findRun(right.runId)?.number || 0;
    return leftRun - rightRun || left.modelRequestId.localeCompare(right.modelRequestId);
  });
  for (const preview of previews) {
    const card = el("article", {
      className: "preview-card",
      dataset: { testid: "preview", requestId: preview.modelRequestId },
    }, [
      el("div", { className: "preview-header" }, [
        el("span", {
          className: "card-title",
          text: `实时预览 · ${preview.modelRequestId} · 尝试 ${preview.attemptNumber}`,
        }),
        el("div", { className: "summary-line" }, [
          badge("实时", "neutral"),
          preview.verificationId ? badge("验收", "warning") : null,
        ]),
      ]),
    ]);
    if (preview.text) {
      card.append(el("pre", { text: preview.text }));
    }
    for (const [providerCallId, call] of preview.toolCalls.entries()) {
      card.append(el("div", { className: "tool-call" }, [
        el("div", { className: "tool-call-header" }, [
          el("span", { className: "tool-name", text: call.toolName || "工具调用" }),
          el("span", { className: "muted small mono", text: providerCallId }),
        ]),
        el("pre", { text: call.fragment }),
      ]));
    }
    if (!preview.text && preview.toolCalls.size === 0) {
      card.append(el("div", { className: "muted small", text: "等待片段…" }));
    }
    container.append(card);
  }
}

function renderInspector() {
  renderRunPanel();
  renderTaskPanel();
}

function renderRunPanel() {
  const panel = $("#run-panel");
  panel.replaceChildren();
  const run = selectedRun();
  if (!run) {
    panel.append(el("div", { className: "panel-card" }, [
      el("h3", { text: "当前 run" }),
      el("p", { className: "muted small", text: "这个 Session 还没有 run。" }),
    ]));
    return;
  }
  const runCard = el("div", { className: "panel-card" }, [
    el("h3", { text: "当前 run" }),
    el("div", { className: "summary-line" }, [
      el("span", { className: "mono small", text: run.runId, dataset: { testid: "run-id" } }),
      statusBadge(run.status),
      phaseBadge(run.phase),
    ]),
    el("div", { className: "small", dataset: { testid: "run-status", status: run.status } },
      [el("span", { text: `状态：${STATUS_LABELS[run.status] || run.status}` })]),
    el("div", { className: "small", dataset: { testid: "run-phase" } },
      [el("span", { text: `阶段：${run.phase ? PHASE_LABELS[run.phase] || run.phase : "未开始"}` })]),
  ]);
  if (run.reason) {
    runCard.append(el("div", {
      className: "reason small",
      text: `原因：${run.reason}`,
      dataset: { testid: "run-reason" },
    }));
  }
  panel.append(runCard);
  if (state.pendingApproval) {
    panel.append(renderApprovalCard(state.pendingApproval));
  }
  panel.append(renderReportsCard());
}

function renderApprovalCard(approval) {
  const card = el("div", {
    className: "panel-card approval-card",
    dataset: { testid: "approval-card", toolCallId: approval.toolCallId },
  }, [
    el("h3", { text: "待审批工具调用" }),
    el("div", { className: "summary-line" }, [
      el("span", { className: "tool-name", text: approval.toolName }),
      approval.verificationId ? badge("验收", "warning") : badge("Executor", "neutral"),
      el("span", { className: "muted small mono", text: approval.toolCallId }),
    ]),
  ]);
  const args = approval.arguments || {};
  if (typeof args.command === "string") {
    card.append(el("div", { className: "small", text: "命令" }));
    card.append(el("pre", {
      className: "approval-command",
      text: args.command,
      dataset: { testid: "approval-command" },
    }));
  }
  card.append(el("details", {}, [
    el("summary", { text: "完整参数" }),
    el("pre", { text: formatJson(args) }),
  ]));
  if (approval.networkTargets && approval.networkTargets.length > 0) {
    card.append(el("div", { className: "small", text: `联网目标：${approval.networkTargets.join(", ")}` }));
  } else {
    card.append(el("div", { className: "muted small", text: "离线调用，不需要联网目标。" }));
  }
  let directoryChoice;
  if (approval.directory?.grantId) {
    card.append(el("div", { className: "small", text: `已获只读授权的工作目录 · ${approval.directory.requested}` }));
    if (approval.directory.worktree) {
      card.append(el("div", { className: "muted small", text: `Git 工作树 · ${approval.directory.worktree}` }));
    }
  }
  if (approval.directory && !approval.directory.grantId) {
    const directory = approval.directory;
    const root = el("select", { attrs: { "aria-label": "允许读取的目录" } }, [
      el("option", { value: "DIRECTORY", text: directory.requested }),
    ]);
    if (directory.worktree && directory.worktree !== directory.requested) {
      root.append(el("option", { value: "WORKTREE", text: `整个 Git 工作树 · ${directory.worktree}` }));
    }
    const scope = el("select", { attrs: { "aria-label": "授权期限" } }, [
      el("option", { value: "ONCE", text: "仅本次调用" }),
      el("option", { value: "TASK", text: "当前 Task 的所有 Session" }),
    ]);
    card.append(el("label", { text: "允许只读访问 " }, [root]), el("label", { text: "授权期限 " }, [scope]));
    const selected = state.directorySelection;
    if (selected?.call === approval.toolCallId) {
      root.value = selected.root;
      scope.value = selected.scope;
    }
    const remember = () => {
      state.directorySelection = { call: approval.toolCallId, root: root.value, scope: scope.value };
    };
    root.addEventListener("change", remember);
    scope.addEventListener("change", remember);
    directoryChoice = () => `${root.value}_${scope.value}`;
  }
  card.append(el("div", { className: "approval-actions" }, [
    el("button", {
      type: "button",
      className: "primary-button",
      text: "批准",
      dataset: { testid: "approve-tool" },
      onClick: () => decideApproval("APPROVED", directoryChoice?.()),
    }),
    el("button", {
      type: "button",
      className: "danger-button",
      text: "拒绝",
      dataset: { testid: "deny-tool" },
      onClick: () => decideApproval("DENIED"),
    }),
  ]));
  return card;
}

function renderReportsCard() {
  const card = el("div", { className: "panel-card", dataset: { testid: "reports" } }, [
    el("h3", { text: "验收报告" }),
  ]);
  if (!state.reports || state.reports.length === 0) {
    card.append(el("p", { className: "muted small", text: "当前 run 尚无验收报告。" }));
    return card;
  }
  const results = new Map(state.history.verificationResults.map(result => [result.verificationId, result]));
  for (const evidence of state.reports) {
    const report = evidence.report;
    const superseded = results.get(report.verificationId)?.superseded;
    const item = el("div", {
      className: "report",
      dataset: { testid: "report", verificationId: report.verificationId },
    }, [
      el("div", { className: "summary-line" }, [
        badge(report.passed ? "通过" : "未通过", superseded ? "neutral" : (report.passed ? "success" : "failure")),
        superseded ? badge("已归档", "neutral") : null,
        el("span", { className: "muted small", text: `证据序号 ${evidence.sequence}` }),
      ]),
      el("div", { className: "message-body", text: report.summary }),
    ]);
    if (report.evidence && report.evidence.length > 0) {
      item.append(el("ul", { className: "list small" },
        report.evidence.map((text) => el("li", { text }))));
    }
    card.append(item);
  }
  return card;
}

function renderTaskPanel() {
  const panel = $("#task-panel");
  panel.replaceChildren();
  if (!state.details) {
    panel.append(el("div", { className: "panel-card" }, [
      el("h3", { text: "Task" }),
      el("p", { className: "muted small", text: "选择 Session 后查看绑定的 Task。" }),
    ]));
    return;
  }
  if (state.taskLoading) {
    panel.append(el("div", { className: "panel-card" }, [
      el("h3", { text: "Task" }),
      el("p", { className: "muted small", text: "Task 加载中…" }),
    ]));
    return;
  }
  if (!state.task || !state.taskLatest) {
    panel.append(el("div", { className: "panel-card" }, [
      el("h3", { text: "Task" }),
      el("p", { className: "muted small", text: "Task 信息尚未加载。" }),
      el("button", {
        type: "button",
        className: "secondary-button",
        text: "重试",
        dataset: { testid: "task-retry" },
        onClick: loadTaskPanel,
      }),
    ]));
    return;
  }
  const task = state.task;
  const historical = task.version !== state.taskLatest.version;
  const card = el("div", { className: "panel-card" }, [
    el("div", { className: "task-toolbar" }, [
      el("div", { className: "summary-line" }, [
        el("span", { className: "card-title", text: task.taskId }),
        badge(`版本 v${task.version}`, historical ? "warning" : "success"),
        historical ? badge("历史版本", "warning") : null,
        badge(`内容版本 v${task.contentVersion}`, "neutral"),
      ]),
      el("div", { className: "inline-actions" }, [
        taskVersionSelect(),
        el("button", {
          type: "button",
          className: "secondary-button",
          text: "刷新",
          dataset: { testid: "task-refresh" },
          onClick: loadTaskPanel,
        }),
        el("button", {
          type: "button",
          className: "secondary-button",
          text: "编辑",
          dataset: { testid: "task-edit" },
          onClick: openTaskEditDialog,
        }),
      ]),
    ]),
  ]);
  card.append(el("p", {
    className: "muted small task-version-hint",
    text: "版本记录每次发布时的 Task 快照。定义或记忆条目（含读取提示）发生变化时，内容版本随之推进。选择历史版本只读查看。",
  }));
  card.append(el("div", { className: "task-section" }, [
    el("h4", { text: "共享目标" }),
    el("div", { className: "message-body", text: task.definition.goal, dataset: { testid: "task-goal" } }),
  ]));
  card.append(el("div", { className: "task-section" }, [
    el("h4", { text: "共享约束" }),
    task.definition.constraints && task.definition.constraints.length > 0
      ? el("ul", { className: "list small", dataset: { testid: "task-constraints" } },
        task.definition.constraints.map((text) => el("li", { text })))
      : el("p", { className: "muted small", text: "没有共享约束。" }),
  ]));
  if (!historical && state.directoryGrants.length) {
    const grants = el("section", { className: "task-section" }, [el("h4", { text: "已授权的只读目录" })]);
    for (const grant of state.directoryGrants) {
      grants.append(el("div", { className: "inline-actions" }, [
        el("code", { text: grant.root }),
        el("button", { type: "button", text: "撤销", onClick: async () => {
          try {
            await request("DELETE", `/tasks/${encodeURIComponent(task.taskId)}/directory-grants/${encodeURIComponent(grant.id)}`);
            await loadTaskPanel();
          } catch (error) { showError(error); }
        } }),
      ]));
    }
    card.append(grants);
  }
  card.append(renderTaskMemory(task));
  card.append(renderTaskCoverage(task));
  card.append(renderTaskChanges());
  panel.append(card);
}

function taskVersionSelect() {
  const select = el("select", {
    dataset: { testid: "task-version-select" },
    title: "选择历史版本只读查看；最新版默认显示",
    attrs: { "aria-label": "查看 Task 版本" },
    onChange: (event) => loadTaskVersion(Number(event.target.value)),
  });
  const versions = new Set((state.taskChanges || []).map((change) => change.version));
  versions.add(state.taskLatest.version);
  for (const version of [...versions].sort((left, right) => right - left)) {
    select.append(el("option", {
      value: version,
      text: version === state.taskLatest.version ? `v${version}（最新）` : `v${version}`,
    }));
  }
  select.value = String(state.task.version);
  return select;
}

function renderTaskMemory(task) {
  const section = el("div", { className: "task-section" }, [el("h4", { text: "语义记忆" })]);
  if (!task.memory || task.memory.length === 0) {
    section.append(el("p", { className: "muted small", text: "暂无已发布记忆。" }));
    return section;
  }
  for (const item of task.memory) {
    const scope = item.scope && item.scope.workspace
      ? `Workspace ${workspaceLabel(item.scope.workspace)}`
      : "共享";
    section.append(el("div", { className: "memory-item" }, [
      el("div", { className: "summary-line" }, [
        el("span", { className: "card-title", text: item.topic }),
        badge(scope, item.scope && item.scope.workspace ? "neutral" : "success"),
      ]),
      el("div", { className: "muted small", text: item.readWhen }),
      el("div", { className: "small message-body", text: item.text }),
      el("div", {
        className: "muted small",
        text: `证据序号：${(item.evidenceSequences || []).join(", ")}`,
      }),
    ]));
  }
  return section;
}

function renderTaskCoverage(task) {
  const section = el("div", { className: "task-section" }, [el("h4", { text: "覆盖范围" })]);
  if (!task.coveredHistory || task.coveredHistory.length === 0) {
    section.append(el("p", { className: "muted small", text: "尚未覆盖 History 区间。" }));
    return section;
  }
  section.append(el("ul", { className: "list small" }, task.coveredHistory.map((range) => el("li", {
    text: `${range.sessionId} · 证据 ${range.afterEvidenceSequence + 1}–${range.throughEvidenceSequence}`,
  }))));
  return section;
}

function renderTaskChanges() {
  const section = el("div", { className: "task-section", dataset: { testid: "task-changes" } },
    [el("h4", { text: "变更记录" })]);
  if (!state.taskChanges || state.taskChanges.length === 0) {
    section.append(el("p", { className: "muted small", text: "尚无变更记录。" }));
    return section;
  }
  for (const change of [...state.taskChanges].sort((left, right) => right.version - left.version)) {
    const item = el("details", { className: "change-item" }, [
      el("summary", { text: `v${change.version} · ${change.description}` }),
      el("div", { className: "summary-line small" }, [
        change.definitionChanged ? badge("定义变化", "warning") : null,
        change.contentChanged ? badge("内容变化", "neutral") : badge("仅覆盖/审阅", "neutral"),
      ]),
    ]);
    if (change.sourceHistory && change.sourceHistory.length > 0) {
      item.append(el("div", { className: "small", text: "来源区间：" }));
      item.append(el("ul", { className: "list small" }, change.sourceHistory.map((range) => el("li", {
        text: `${range.sessionId} · 证据 ${range.afterEvidenceSequence + 1}–${range.throughEvidenceSequence}`,
      }))));
    }
    if (change.completedRolloutIds && change.completedRolloutIds.length > 0) {
      item.append(el("div", { className: "small", text: `完成 rollout：${change.completedRolloutIds.join(", ")}` }));
    }
    if (change.incorporatedNoteIds && change.incorporatedNoteIds.length > 0) {
      item.append(el("div", { className: "small", text: `采用笔记：${change.incorporatedNoteIds.join(", ")}` }));
    }
    for (const edit of change.memoryEdits || []) {
      const scope = edit.scope && edit.scope.workspace
        ? `Workspace ${workspaceLabel(edit.scope.workspace)}`
        : "共享";
      const body = el("div", { className: "change-item" }, [
        el("div", { className: "summary-line" }, [
          badge(MEMORY_EDIT_LABELS[edit.kind] || edit.kind, "neutral"),
          el("span", { className: "card-title", text: edit.topic }),
          badge(scope, edit.scope && edit.scope.workspace ? "neutral" : "success"),
        ]),
      ]);
      if (edit.readWhen) {
        body.append(el("div", { className: "muted small", text: edit.readWhen }));
      }
      if (edit.text) {
        body.append(el("div", { className: "small message-body", text: edit.text }));
      }
      if (edit.reason) {
        body.append(el("div", { className: "muted small", text: `理由：${edit.reason}` }));
      }
      body.append(el("div", {
        className: "muted small",
        text: `证据：${(edit.evidenceSequences || []).join(", ")}`,
      }));
      if (edit.sourceMaterials && edit.sourceMaterials.length > 0) {
        body.append(el("div", {
          className: "muted small",
          text: `材料：${edit.sourceMaterials.join(", ")}`,
        }));
      }
      item.append(body);
    }
    section.append(item);
  }
  return section;
}

function renderConnection() {
  const node = $("#connection-state");
  node.textContent = {
    idle: "未连接",
    connecting: "连接中",
    connected: "已连接",
    reconnecting: "重连中",
    error: "连接失败",
  }[state.connection] || "未连接";
  node.className = `connection-state ${state.connection}`;
}

function renderComposer() {
  const input = $("#composer-input");
  const button = $("#send-message");
  const hint = $("#composer-hint");
  const hasSession = Boolean(state.details);
  input.disabled = !hasSession || state.sending;
  button.disabled = !hasSession || state.sending;
  button.textContent = state.sending ? "发送中…" : "发送";
  if (!hasSession) {
    hint.textContent = "选择 Session 后发送消息。";
    return;
  }
  if (state.composerRequest) {
    hint.textContent = "发送失败后重试会沿用同一请求 ID。";
  } else if (hasUnfinishedRun()) {
    hint.textContent = "当前有未结束的 run，消息会追加到该 run。";
  } else {
    hint.textContent = "发送消息会创建新的 run。";
  }
}

function bindEvents() {
  $("#new-session-button").addEventListener("click", openSessionDialog);
  $("#refresh-sessions").addEventListener("click", async () => {
    await loadSessions();
    showToast("会话列表已刷新", "success");
  });
  $("#cancel-session").addEventListener("click", closeSessionDialog);
  $("#session-form").addEventListener("submit", createSession);
  for (const radio of document.querySelectorAll('input[name="task-source"]')) {
    radio.addEventListener("change", syncTaskSourceFields);
  }
  $("#cancel-task-edit").addEventListener("click", closeTaskEditDialog);
  $("#task-edit-form").addEventListener("submit", saveTaskEdit);
  $("#composer-form").addEventListener("submit", sendMessage);
  $("#composer-input").addEventListener("keydown", (event) => {
    if ((event.ctrlKey || event.metaKey) && event.key === "Enter") {
      $("#composer-form").requestSubmit();
    }
  });
  $("#toggle-sidebar").addEventListener("click", () => {
    document.body.classList.toggle("sidebar-open");
  });
  $("#close-inspector").addEventListener("click", closeInspector);
  window.addEventListener("resize", renderHeader);
  window.addEventListener("hashchange", () => {
    const target = decodeURIComponent(location.hash.slice(1));
    if (target && target !== state.sessionId) {
      selectSession(target);
    }
  });
  window.addEventListener("beforeunload", stopUpdates);
}

async function init() {
  bindEvents();
  await loadSessions();
  const target = decodeURIComponent(location.hash.slice(1))
    || state.sessions[0]?.sessionId
    || null;
  if (target) {
    await selectSession(target);
  } else {
    renderAll();
  }
}

init().catch((error) => {
  showError(error);
  renderAll();
});
