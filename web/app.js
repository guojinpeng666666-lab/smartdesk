const TOKEN_KEY = "smartdesk_token";
const USER_KEY = "smartdesk_user";

let askTimerHandle = null;
let draftTimerHandle = null;
let lastQuestion = "";
let currentUser = null;

const el = (id) => document.getElementById(id);

function getToken() {
  return localStorage.getItem(TOKEN_KEY) || "";
}

function setSession(token, user) {
  localStorage.setItem(TOKEN_KEY, token);
  localStorage.setItem(USER_KEY, JSON.stringify(user));
}

function clearSession() {
  localStorage.removeItem(TOKEN_KEY);
  localStorage.removeItem(USER_KEY);
}

async function apiFetch(path, options = {}) {
  const headers = Object.assign({ "Content-Type": "application/json" }, options.headers || {});
  const token = getToken();
  if (token) {
    headers["Authorization"] = `Bearer ${token}`;
  }
  const resp = await fetch(path, Object.assign({}, options, { headers }));
  if (resp.status === 401) {
    clearSession();
    showLoginView();
    throw new Error("登录状态已失效，请重新登录");
  }
  const text = await resp.text();
  const data = text ? JSON.parse(text) : null;
  if (!resp.ok) {
    throw new Error((data && data.message) || `请求失败 (${resp.status})`);
  }
  return data;
}

function showLoginView() {
  el("login-view").classList.remove("hidden");
  el("app-view").classList.add("hidden");
  el("user-bar").classList.add("hidden");
}

function showAppView(user) {
  currentUser = user;
  el("login-view").classList.add("hidden");
  el("app-view").classList.remove("hidden");
  el("user-bar").classList.remove("hidden");
  el("user-badge").textContent = `${user.username} (${user.role} · ${user.department})`;
  const ticketTab = document.querySelector('.tab[data-tab="tickets"]');
  if (ticketTab) {
    ticketTab.textContent = user.role === "EMPLOYEE" ? "我的工单" : "全部工单";
  }
}

function switchTab(tabName) {
  document.querySelectorAll(".tab").forEach((btn) => {
    btn.classList.toggle("active", btn.dataset.tab === tabName);
  });
  ["ask", "create-ticket", "tickets"].forEach((name) => {
    el(`tab-${name}`).classList.toggle("hidden", name !== tabName);
  });
  if (tabName === "tickets") {
    loadTickets();
  }
}

function goCreateTicketWithQuestion(questionText) {
  switchTab("create-ticket");
  const title = questionText.length > 60 ? `${questionText.slice(0, 60)}...` : questionText;
  el("ticket-title").value = title;
  el("ticket-desc").value = `智能问答未能解决以下问题，申请人工支持：\n${questionText}`;
  el("ticket-msg").textContent = "";
  el("ticket-error").classList.add("hidden");
}

function escapeHtml(str) {
  return String(str)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function renderAskResult(data) {
  const container = el("ask-result");
  container.classList.remove("hidden");

  if (data.degraded) {
    container.innerHTML = `
      <div class="alert alert-error">
        <strong>服务降级提示：</strong>${escapeHtml(data.answer)}
        <div class="answer-meta">原因：${escapeHtml(data.reason || "unavailable")} · 耗时 ${data.latencyMs} ms</div>
        <div style="margin-top:12px;">
          <button id="fallback-ticket-btn" class="btn btn-warning" type="button">带入问题去提交工单</button>
        </div>
      </div>
    `;
    el("fallback-ticket-btn").addEventListener("click", () => goCreateTicketWithQuestion(lastQuestion));
    return;
  }

  if (data.refused) {
    container.innerHTML = `
      <div class="alert alert-warning">
        <strong>未命中可靠知识库依据（已触发防幻觉拒答）：</strong>${escapeHtml(data.answer)}
        <div class="answer-meta">拒答原因：${escapeHtml(data.reason || "refused")} · 最高相似度 ${Number(data.maxSimilarity || 0).toFixed(3)} · 耗时 ${data.latencyMs} ms</div>
        <div style="margin-top:12px;">
          <button id="refused-ticket-btn" class="btn btn-warning" type="button">带入问题去提交工单</button>
        </div>
      </div>
    `;
    el("refused-ticket-btn").addEventListener("click", () => goCreateTicketWithQuestion(lastQuestion));
    return;
  }

  const citationsHtml = (data.citations || []).map((c) => `
    <div class="citation-item">
      <strong>[${c.index}]</strong> ${escapeHtml(c.file)} · ${escapeHtml(c.heading)}
      <span class="muted">（相似度 ${Number(c.similarity).toFixed(3)}）</span>
    </div>
  `).join("");

  container.innerHTML = `
    <div class="answer-box">
      <div class="answer-text">${escapeHtml(data.answer)}</div>
      <div class="answer-meta">${data.cached ? "命中缓存 · " : ""}模型：${escapeHtml(data.model || "-")} · 最高相似度 ${Number(data.maxSimilarity || 0).toFixed(3)} · 耗时 ${data.latencyMs} ms</div>
      <div class="citations">
        <strong>参考引用</strong>
        ${citationsHtml || '<div class="muted">无引用明细</div>'}
      </div>
    </div>
  `;
}

function formatSlaMinutes(mins) {
  if (mins === null || mins === undefined) return "—";
  return mins < 0 ? `已超期 ${Math.abs(mins)} 分钟` : `剩余 ${mins} 分钟`;
}

function renderSlaBadge(t) {
  const status = t.slaStatus || "NORMAL";
  if (status === "RESPONSE_BREACHED") {
    return `<span class="sla-pill sla-breached">首响超期 (${t.slaRemainingMinutes} 分钟)</span>`;
  }
  if (status === "RESOLVE_BREACHED") {
    return `<span class="sla-pill sla-breached">解决超期 (${t.slaRemainingMinutes} 分钟)</span>`;
  }
  if (t.status === "RESOLVED" || t.status === "CLOSED") {
    return `<span class="sla-pill sla-normal">正常 (已解决)</span>`;
  }
  return `<span class="sla-pill sla-normal">正常 (余 ${t.slaRemainingMinutes} 分钟)</span>`;
}

function renderSlaPanel(t) {
  const responseNote = t.firstResponseAt
    ? `已首响（${escapeHtml(t.firstResponseAt.replace("T", " "))}）`
    : (t.status === "RESOLVED" || t.status === "CLOSED" ? "已完结" : formatSlaMinutes(t.responseRemainingMinutes));
  const resolveNote = (t.status === "RESOLVED" || t.status === "CLOSED")
    ? "已解决（SLA 已终止）"
    : formatSlaMinutes(t.resolveRemainingMinutes);
  return `
    <div class="triage-panel">
      <div class="triage-header">
        <strong>SLA 时限与剩余时间</strong>
        ${renderSlaBadge(t)}
      </div>
      <div class="muted">
        首响期限：${escapeHtml((t.responseDueAt || "—").replace("T", " "))}（${escapeHtml(responseNote)}）
        <br />
        解决期限：${escapeHtml((t.resolveDueAt || "—").replace("T", " "))}（${escapeHtml(resolveNote)}）
      </div>
    </div>
  `;
}

async function loadTickets() {
  const tbody = el("tickets-tbody");
  const table = el("tickets-table");
  const empty = el("tickets-empty");
  const detailBox = el("ticket-detail-box");
  detailBox.classList.add("hidden");

  try {
    const onlyBreached = Boolean(el("filter-sla-breached")?.checked);
    const url = onlyBreached ? "/api/tickets?sla=breached" : "/api/tickets";
    const tickets = await apiFetch(url);
    if (!tickets || tickets.length === 0) {
      table.classList.add("hidden");
      empty.textContent = onlyBreached ? "暂无 SLA 超期工单。" : "暂无工单记录。";
      empty.classList.remove("hidden");
      return;
    }
    empty.classList.add("hidden");
    table.classList.remove("hidden");
    tbody.innerHTML = tickets.map((t) => `
      <tr data-id="${t.id}">
        <td>#${t.id}</td>
        <td>${escapeHtml(t.title)}</td>
        <td>${escapeHtml(t.category)}</td>
        <td>${escapeHtml(t.priority)}</td>
        <td><span class="status-pill">${escapeHtml(t.status)}</span></td>
        <td>${renderSlaBadge(t)}</td>
        <td>${escapeHtml(t.assigneeUsername || "未指派")}</td>
        <td>${escapeHtml((t.updatedAt || "").replace("T", " "))}</td>
      </tr>
    `).join("");

    tbody.querySelectorAll("tr").forEach((row) => {
      row.addEventListener("click", () => loadTicketDetail(row.dataset.id));
    });
  } catch (err) {
    empty.textContent = err.message;
    empty.classList.remove("hidden");
    table.classList.add("hidden");
  }
}

function renderTriagePanel(t) {
  if (!currentUser || currentUser.role === "EMPLOYEE") {
    return "";
  }
  const hasSuggestion = Boolean(t.suggestedCategory);
  const catDiff = hasSuggestion && t.suggestedCategory !== t.category;
  const priDiff = hasSuggestion && t.suggestedPriority !== t.priority;

  return `
    <div class="triage-panel">
      <div class="triage-header">
        <strong>AI 智能分诊与人工确认</strong>
        <div class="row-actions">
          <button id="btn-ai-triage" class="btn btn-primary" type="button">AI 分诊</button>
          <button id="btn-apply-triage" class="btn btn-warning" type="button" ${hasSuggestion ? "" : "disabled"}>采纳建议</button>
        </div>
      </div>
      <div id="triage-loading" class="loading-box hidden" style="margin-top:8px;">
        <div class="spinner"></div>
        <div class="loading-title">正在执行 AI 分诊分析，请稍候…</div>
      </div>
      <div id="triage-msg" class="hidden"></div>
      <table class="compare-table">
        <thead>
          <tr><th>维度</th><th>当前实际值</th><th>AI 建议值</th><th>对比</th></tr>
        </thead>
        <tbody>
          <tr>
            <td>分类</td>
            <td>${escapeHtml(t.category)}</td>
            <td>${escapeHtml(t.suggestedCategory || "未生成")}</td>
            <td>${hasSuggestion ? `<span class="diff-tag ${catDiff ? "diff-changed" : "diff-same"}">${catDiff ? "建议调整" : "一致"}</span>` : "-"}</td>
          </tr>
          <tr>
            <td>优先级</td>
            <td>${escapeHtml(t.priority)}</td>
            <td>${escapeHtml(t.suggestedPriority || "未生成")}</td>
            <td>${hasSuggestion ? `<span class="diff-tag ${priDiff ? "diff-changed" : "diff-same"}">${priDiff ? "建议调整" : "一致"}</span>` : "-"}</td>
          </tr>
          <tr>
            <td>处理人 / 建议层级</td>
            <td>${escapeHtml(t.assigneeUsername || "未指派")}</td>
            <td>${escapeHtml(t.suggestedAssigneeRole || "未生成")}</td>
            <td>${hasSuggestion ? `<span class="diff-tag diff-same">建议 ${escapeHtml(t.suggestedAssigneeRole)}</span>` : "-"}</td>
          </tr>
          <tr>
            <td>AI 摘要</td>
            <td colspan="3">${escapeHtml(t.triageSummary || "尚未触发 AI 分诊")}</td>
          </tr>
          <tr>
            <td>判断依据</td>
            <td colspan="3">${escapeHtml(t.triageReason || "—")}</td>
          </tr>
        </tbody>
      </table>
    </div>
  `;
}

async function loadSimilarTickets(ticketId) {
  const box = el("similar-box");
  if (!box) return;
  try {
    const res = await apiFetch(`/api/tickets/${ticketId}/similar?topK=5`);
    if (res.degraded) {
      box.innerHTML = `<strong>相似工单推荐</strong><div class="muted">${escapeHtml(res.message || "相似工单推荐暂不可用")}</div>`;
      return;
    }
    const items = res.items || [];
    if (items.length === 0) {
      box.innerHTML = `<strong>相似工单推荐</strong><div class="muted">暂无相似历史工单</div>`;
      return;
    }
    const rows = items.map((x) => `
      <li>#${x.id} ${escapeHtml(x.title)} · <span class="status-pill">${escapeHtml(x.status)}</span> · 相似度 ${Number(x.similarity).toFixed(3)}</li>
    `).join("");
    box.innerHTML = `<strong>相似工单推荐</strong><ul>${rows}</ul>`;
  } catch (err) {
    box.innerHTML = `<strong>相似工单推荐</strong><div class="muted">${escapeHtml(err.message)}</div>`;
  }
}

function renderDraftPanel(t) {
  if (!currentUser || currentUser.role === "EMPLOYEE") {
    return "";
  }
  return `
    <div class="triage-panel">
      <div class="triage-header">
        <strong>AI 回复草稿生成（仅作草稿，人工修改后自行复制）</strong>
        <div class="row-actions">
          <button id="btn-ai-draft" class="btn btn-primary" type="button">生成回复草稿</button>
          <button id="btn-copy-draft" class="btn btn-ghost" type="button" disabled>复制草稿</button>
        </div>
      </div>
      <div id="draft-loading" class="loading-box hidden" style="margin-top:8px;">
        <div class="spinner"></div>
        <div>
          <div class="loading-title">正在检索知识库并生成回复草稿，请稍候…</div>
          <div id="draft-timer" class="muted">生成可能需要 20~40 秒，已等待 0 秒</div>
        </div>
      </div>
      <div id="draft-msg" class="hidden"></div>
      <textarea id="draft-textarea" class="draft-textarea" rows="7" placeholder="点击「生成回复草稿」后，可在此直接编辑修改草稿内容…"></textarea>
      <div id="draft-citations" class="citations hidden"></div>
    </div>
  `;
}

async function loadTicketDetail(id) {
  const detailBox = el("ticket-detail-box");
  if (draftTimerHandle) {
    clearInterval(draftTimerHandle);
    draftTimerHandle = null;
  }
  try {
    const detail = await apiFetch(`/api/tickets/${id}`);
    const t = detail.ticket;
    const logs = (detail.auditLogs || []).map((l) => `
      <li>[${escapeHtml(l.createdAt)}] ${escapeHtml(l.operatorUsername)} · ${escapeHtml(l.action)} (${escapeHtml(l.fromStatus || "-")} → ${escapeHtml(l.toStatus || "-")})：${escapeHtml(l.detail || "")}</li>
    `).join("");
    detailBox.innerHTML = `
      <div><strong>工单 #${t.id}：${escapeHtml(t.title)}</strong></div>
      <div class="muted" style="margin:6px 0;">提交人：${escapeHtml(t.creatorUsername)} · 分类：${escapeHtml(t.category)} · 优先级：${escapeHtml(t.priority)} · 状态：${escapeHtml(t.status)} · 处理人：${escapeHtml(t.assigneeUsername || "未指派")}</div>
      <div>${escapeHtml(t.description)}</div>
      ${renderSlaPanel(t)}
      ${renderTriagePanel(t)}
      ${renderDraftPanel(t)}
      <div id="similar-box" class="triage-panel"><strong>相似工单推荐</strong><div class="muted">加载中…</div></div>
      <div style="margin-top:10px;"><strong>流转审计记录：</strong><ul>${logs || "<li>暂无流转记录</li>"}</ul></div>
    `;
    detailBox.classList.remove("hidden");
    loadSimilarTickets(t.id);

    const draftBtn = el("btn-ai-draft");
    const copyDraftBtn = el("btn-copy-draft");
    if (draftBtn) {
      draftBtn.addEventListener("click", async () => {
        draftBtn.disabled = true;
        if (copyDraftBtn) copyDraftBtn.disabled = true;
        const loading = el("draft-loading");
        const msgBox = el("draft-msg");
        const citBox = el("draft-citations");
        const textarea = el("draft-textarea");
        msgBox.classList.add("hidden");
        citBox.classList.add("hidden");
        loading.classList.remove("hidden");

        let seconds = 0;
        el("draft-timer").textContent = "生成可能需要 20~40 秒，已等待 0 秒";
        if (draftTimerHandle) clearInterval(draftTimerHandle);
        draftTimerHandle = setInterval(() => {
          seconds += 1;
          const timerEl = el("draft-timer");
          if (timerEl) timerEl.textContent = `生成可能需要 20~40 秒，已等待 ${seconds} 秒`;
        }, 1000);

        try {
          const res = await apiFetch(`/api/tickets/${t.id}/draft`, { method: "POST" });
          if (res.degraded) {
            msgBox.className = "alert alert-error";
            msgBox.textContent = `${res.message || "AI 回复草稿暂不可用，请人工编写回复"}（耗时 ${res.latencyMs} ms）`;
            msgBox.classList.remove("hidden");
          } else {
            textarea.value = res.draft || "";
            if (copyDraftBtn) copyDraftBtn.disabled = !textarea.value;
            if (res.refusedGrounding) {
              msgBox.className = "alert alert-warning";
              msgBox.textContent = `知识库无直接依据，已生成「致歉 + 需要补充的信息清单」型草稿（耗时 ${res.latencyMs} ms）`;
            } else {
              msgBox.className = "alert diff-same";
              msgBox.textContent = `已生成带知识库引用的回复草稿（耗时 ${res.latencyMs} ms），修改后可点击「复制草稿」使用`;
            }
            msgBox.classList.remove("hidden");
            const cits = res.citations || [];
            if (cits.length > 0) {
              citBox.innerHTML = `<strong>草稿参考引用</strong>` + cits.map((c) => `
                <div class="citation-item">
                  <strong>[${c.index}]</strong> ${escapeHtml(c.file)} · ${escapeHtml(c.heading)}
                  <span class="muted">（相似度 ${Number(c.similarity).toFixed(3)}）</span>
                </div>
              `).join("");
              citBox.classList.remove("hidden");
            }
          }
        } catch (err) {
          msgBox.className = "alert alert-error";
          msgBox.textContent = err.message;
          msgBox.classList.remove("hidden");
        } finally {
          if (draftTimerHandle) {
            clearInterval(draftTimerHandle);
            draftTimerHandle = null;
          }
          if (el("draft-loading")) el("draft-loading").classList.add("hidden");
          if (el("btn-ai-draft")) el("btn-ai-draft").disabled = false;
        }
      });
    }
    if (copyDraftBtn) {
      copyDraftBtn.addEventListener("click", async () => {
        const text = el("draft-textarea")?.value || "";
        if (!text) return;
        try {
          await navigator.clipboard.writeText(text);
          const msgBox = el("draft-msg");
          msgBox.className = "alert diff-same";
          msgBox.textContent = "已复制到剪贴板，请自行粘贴发送";
          msgBox.classList.remove("hidden");
        } catch {
          el("draft-textarea").select();
          document.execCommand("copy");
        }
      });
    }

    const triageBtn = el("btn-ai-triage");
    const applyBtn = el("btn-apply-triage");
    if (triageBtn) {
      triageBtn.addEventListener("click", async () => {
        triageBtn.disabled = true;
        if (applyBtn) applyBtn.disabled = true;
        el("triage-loading").classList.remove("hidden");
        el("triage-msg").classList.add("hidden");
        try {
          const res = await apiFetch(`/api/tickets/${t.id}/triage`, { method: "POST" });
          await loadTicketDetail(t.id);
          if (res.degraded) {
            const msgBox = el("triage-msg");
            msgBox.className = "alert alert-error";
            msgBox.textContent = `${res.message || "AI 分诊暂不可用，请直接人工分诊"}（耗时 ${res.latencyMs} ms）`;
            msgBox.classList.remove("hidden");
          }
        } catch (err) {
          const msgBox = el("triage-msg");
          msgBox.className = "alert alert-error";
          msgBox.textContent = err.message;
          msgBox.classList.remove("hidden");
        } finally {
          const loading = el("triage-loading");
          if (loading) loading.classList.add("hidden");
          if (el("btn-ai-triage")) el("btn-ai-triage").disabled = false;
        }
      });
    }
    if (applyBtn) {
      applyBtn.addEventListener("click", async () => {
        applyBtn.disabled = true;
        try {
          await apiFetch(`/api/tickets/${t.id}/triage/apply`, { method: "POST", body: "{}" });
          await loadTickets();
          await loadTicketDetail(t.id);
        } catch (err) {
          const msgBox = el("triage-msg");
          msgBox.className = "alert alert-error";
          msgBox.textContent = err.message;
          msgBox.classList.remove("hidden");
          applyBtn.disabled = false;
        }
      });
    }
  } catch (err) {
    detailBox.textContent = err.message;
    detailBox.classList.remove("hidden");
  }
}

document.addEventListener("DOMContentLoaded", async () => {
  document.querySelectorAll(".tab").forEach((btn) => {
    btn.addEventListener("click", () => switchTab(btn.dataset.tab));
  });

  el("logout-btn").addEventListener("click", () => {
    clearSession();
    showLoginView();
  });

  el("refresh-tickets").addEventListener("click", loadTickets);
  if (el("filter-sla-breached")) {
    el("filter-sla-breached").addEventListener("change", loadTickets);
  }

  el("login-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    el("login-error").classList.add("hidden");
    try {
      const data = await apiFetch("/api/auth/login", {
        method: "POST",
        body: JSON.stringify({
          username: el("login-username").value.trim(),
          password: el("login-password").value
        })
      });
      setSession(data.token, data.user);
      showAppView(data.user);
      switchTab("ask");
    } catch (err) {
      el("login-error").textContent = err.message;
      el("login-error").classList.remove("hidden");
    }
  });

  el("ask-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const question = el("ask-input").value.trim();
    if (!question) return;
    lastQuestion = question;

    el("ask-submit").disabled = true;
    el("ask-result").classList.add("hidden");
    el("ask-loading").classList.remove("hidden");
    let seconds = 0;
    el("ask-timer").textContent = "首次生成约需 20~40 秒，已等待 0 秒";
    askTimerHandle = setInterval(() => {
      seconds += 1;
      el("ask-timer").textContent = `首次生成约需 20~40 秒，已等待 ${seconds} 秒`;
    }, 1000);

    try {
      const data = await apiFetch("/api/ask", {
        method: "POST",
        body: JSON.stringify({ question })
      });
      renderAskResult(data);
    } catch (err) {
      el("ask-result").innerHTML = `<div class="alert alert-error">${escapeHtml(err.message)}</div>`;
      el("ask-result").classList.remove("hidden");
    } finally {
      clearInterval(askTimerHandle);
      el("ask-loading").classList.add("hidden");
      el("ask-submit").disabled = false;
    }
  });

  el("ticket-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    el("ticket-error").classList.add("hidden");
    el("ticket-submit").disabled = true;
    try {
      const created = await apiFetch("/api/tickets", {
        method: "POST",
        body: JSON.stringify({
          title: el("ticket-title").value.trim(),
          category: el("ticket-category").value,
          priority: el("ticket-priority").value,
          description: el("ticket-desc").value.trim()
        })
      });
      el("ticket-title").value = "";
      el("ticket-desc").value = "";
      el("ticket-msg").textContent = `工单 #${created.id} 提交成功`;
      switchTab("tickets");
    } catch (err) {
      el("ticket-error").textContent = err.message;
      el("ticket-error").classList.remove("hidden");
    } finally {
      el("ticket-submit").disabled = false;
    }
  });

  if (getToken()) {
    try {
      const me = await apiFetch("/api/auth/me");
      showAppView(me);
      return;
    } catch {
      clearSession();
    }
  }
  showLoginView();
});
