(function () {
    'use strict';

    // 后端实际端口可由 server.port 覆盖，因此正常部署一律使用页面同源地址。
    // 只有 IDEA 内置静态预览（63342）需要转发到默认的本地后端端口。
    var API_BASE = location.port === '63342' ? 'http://localhost:8080' : '';

    const THEME_KEY = 'novel_factory_theme';

    // 作业 ID 持久化：章节计划裁决的等待窗口可达数小时，刷新页面不应把进行中的作业"弄丢"
    const JOB_KEY = 'novel_factory_job_id';

    // ===== 主题切换（日间/夜间，localStorage 持久化） =====
    // 旧版本存的是 light/dark：读取时做一次映射，避免升级后用户的主题选择被重置
    function normalizeTheme(value) {
        if (value === 'day' || value === 'light') return 'day';
        return 'night';
    }

    function currentTheme() {
        return document.body.classList.contains('day') ? 'day' : 'night';
    }

    function applyTheme(theme, persist) {
        var normalized = normalizeTheme(theme);
        document.body.classList.toggle('day', normalized === 'day');
        document.querySelectorAll('.theme-toggle').forEach(function (btn) {
            // 按钮显示的是"点一下会切到哪个主题"，不是当前主题
            btn.textContent = normalized === 'day' ? '夜间' : '日间';
        });
        if (window.recolorParticles) window.recolorParticles();
        if (persist !== false) {
            try { localStorage.setItem(THEME_KEY, normalized); } catch (e) {}
        }
    }

    function toggleTheme() {
        applyTheme(currentTheme() === 'day' ? 'night' : 'day');
    }

    document.querySelectorAll('.theme-toggle').forEach(function (btn) {
        btn.addEventListener('click', toggleTheme);
    });

    // ===== 状态管理 =====
    let currentJobId = null;
    let pollTimer = null;
    let pollFailures = 0;
    let pendingJobPoll = null;
    let currentStoryDir = null;
    // 故事视图的请求序号：连点两个故事时，先发后到的旧响应必须丢弃，
    // 否则列表属于 A 而 currentStoryDir 已是 B，保存会把 A 的正文写进 B
    let storyViewToken = 0;
    // 章节计划裁决：待裁决计划的本地快照（用于比对"用户是否改过"）+ 倒计时定时器

    // ===== DOM 元素 =====
    const btnLogout = document.getElementById('btn-logout');

    // 单体本地应用无登录态：直接进入工作台
    const appPage = document.getElementById('app-page');
    appPage.classList.add('active');

    function logout() {
        currentJobId = null;
        if (pollTimer) {
            clearInterval(pollTimer);
            pollTimer = null;
        }
        window.location.reload();
    }

    btnLogout.addEventListener('click', logout);

    // ===== Tab 切换 =====
    let activeSettingsSection = 'access';

    function switchSettingsSection(section) {
        if (!section) return;
        activeSettingsSection = section;
        document.querySelectorAll('.settings-nav-btn[data-settings-section]').forEach(function (btn) {
            const active = btn.dataset.settingsSection === section;
            btn.classList.toggle('active', active);
            btn.setAttribute('aria-selected', active ? 'true' : 'false');
        });
        document.querySelectorAll('.settings-pane').forEach(function (pane) {
            pane.classList.toggle('hidden', pane.id !== 'settings-pane-' + section);
        });
        if (typeof hideModelDropdown === 'function') hideModelDropdown();
        if (section === 'index' && referenceIndexManager) { referenceIndexManager.refresh(); }
    }

    document.querySelectorAll('.settings-nav-btn[data-settings-section]').forEach(function (btn) {
        btn.addEventListener('click', function () {
            switchSettingsSection(btn.dataset.settingsSection);
        });
    });

    document.querySelectorAll('.nav-tab').forEach(function (btn) {
        btn.addEventListener('click', function () {
            document.querySelectorAll('.nav-tab').forEach(function (b) { b.classList.remove('active'); });
            document.querySelectorAll('.tab-content').forEach(function (c) { c.classList.remove('active'); });
            btn.classList.add('active');
            const target = document.getElementById('tab-' + btn.dataset.tab);
            if (target) target.classList.add('active');
            if (btn.dataset.tab !== 'library') clearBookTransientUi();
            syncBookNavigation();
            if (btn.dataset.tab === 'library') { loadStories(); }
            if (btn.dataset.tab === 'settings') {
                loadLlmConfig();
                if (activeSettingsSection === 'index' && referenceIndexManager) { referenceIndexManager.refresh(); }
            }
            if (btn.dataset.tab === 'assets') { loadUserAssets(); }
            // 回到生成页时刷新故事列表：刚写完的故事应能立刻被续写
            if (btn.dataset.tab === 'generate') { loadStoryOptions(); loadMetrics(); }
        });
    });

    // ===== 生成表单 =====
    const form = document.getElementById('generate-form');
    /** 表单版本：草稿或续写读取返回时，若用户已改表单，忽略旧结果。 */
    let generateFormRevision = 0;
    /** 续写读取请求序号：切换故事后旧响应不得覆盖新表单。 */
    let resumeRequest = 0;
    const btnSubmit = document.getElementById('btn-submit');
    const btnCancel = document.getElementById('btn-cancel');
    const jobStatusDiv = document.getElementById('job-status');
    const statusDetail = document.getElementById('status-detail');
    const progressCard = document.getElementById('progress-card');
    const progressBarEl = document.getElementById('progress-bar');
    const progressMetaEl = document.getElementById('progress-meta');
    // 高级（可选）：金手指导通开关与子字段。勾选才提交三件套；不勾选时键缺席（后端按 null
    // = 未声明处理）。注意后端 DTO 虽是 Boolean（支持显式 false），但 checkbox 不勾选时
    // FormData 里没有这个键，前端实际只会发出 true / 缺席两态——"明确没有"等价于不勾选
    const hasCheatMechanismInput = document.getElementById('hasCheatMechanism');
    const cheatFieldsDiv = document.getElementById('cheat-fields');

    function syncCheatFields() {
        if (!hasCheatMechanismInput || !cheatFieldsDiv) return;
        cheatFieldsDiv.classList.toggle('hidden', !hasCheatMechanismInput.checked);
    }

    /**
     * 金手指三件套的可编辑性：新建故事时可改（会写进 story-bible 固化）；
     * 续写时由 bible 决定，这里置为只读——否则“本批改了、下批回退”会让人以为设置丢了。
     */
    function setCheatEditingEnabled(enabled) {
        if (!hasCheatMechanismInput) return;
        hasCheatMechanismInput.disabled = !enabled;
        const nameInput = form.elements['cheatMechanismName'];
        const intervalInput = form.elements['cheatUsageInterval'];
        if (nameInput) nameInput.disabled = !enabled;
        if (intervalInput) intervalInput.disabled = !enabled;
        syncCheatFields();
    }

    if (hasCheatMechanismInput) {
        hasCheatMechanismInput.addEventListener('change', syncCheatFields);
        syncCheatFields();
    }

    /** 字符进度条：26 格，后端在每章开始时更新 currentChapter，轮询到即推进一格 */
    var PROGRESS_WIDTH = 26;

    function renderProgressBar(job) {
        var filled = 0;
        var meta;
        if (job.status === 'CANCELLING') {
            // 停止中：进度条冻结在当前进度。必须放在章号分支之前——轮询到 CANCELLING 时
            // currentChapter 已有值，若先命中章号分支，显示会与取消前完全一致（看不出在停）
            if (job.currentChapter != null && job.totalChapters) {
                filled = Math.min(PROGRESS_WIDTH, Math.max(0,
                    Math.round(PROGRESS_WIDTH * job.currentChapter / job.totalChapters)));
            }
            meta = '停止中：正在等当前步骤结束（已生成章节均已落盘）...';
        } else if (job.currentChapter != null && job.totalChapters) {
            filled = Math.min(PROGRESS_WIDTH, Math.max(0,
                Math.round(PROGRESS_WIDTH * job.currentChapter / job.totalChapters)));
            var pct = Math.min(100, Math.round(job.currentChapter / job.totalChapters * 100));
            meta = '第 ' + job.currentChapter + ' / ' + job.totalChapters + ' 章 · ' + pct + '%';
        } else if (job.status === 'RUNNING') {
            meta = '章节规划中，暂未进入逐章生成...';
        } else {
            meta = '等待生成...';
        }
        var statusNames = { COMPLETED: '批次已完成', BUDGET_EXCEEDED: '预算已耗尽', PLAN_ADJUSTMENT_REQUIRED: '需调整计划', PENDING_FINALE_AUDIT: '终审待核', FAILED: '失败', CANCELLED: '已取消' };
        if (statusNames[job.status]) {
            meta = statusNames[job.status] + ' · ' + meta;
        }
        var bar = '';
        for (var i = 0; i < PROGRESS_WIDTH; i++) { bar += i < filled ? '#' : '-'; }
        progressBarEl.textContent = '[' + bar + ']';
        progressMetaEl.textContent = meta;
    }

    // ===== 文本框自适应高度 =====
    // rows 只当"最小高度"用；内容变长就把框撑高，省得在几百字的大纲/世界观里来回滚动。
    // 超过上限才出现滚动条——否则一篇超长正文会把整页顶到天际。
    var AUTO_GROW_MAX_PX = 460;

    function autoGrow(el) {
        if (!el || el.tagName !== 'TEXTAREA') return;
        // 隐藏元素（切到别的 tab、卡片尚未展开）量不出内容高度，量到的是 0，会把框压扁
        if (el.offsetParent === null) return;
        el.style.height = 'auto';
        var full = el.scrollHeight;
        el.style.height = Math.min(full, AUTO_GROW_MAX_PX) + 'px';
        el.style.overflowY = full > AUTO_GROW_MAX_PX ? 'auto' : 'hidden';
    }

    function autoGrowAll() {
        Array.prototype.forEach.call(
            document.querySelectorAll('#draft-card textarea, #generate-form textarea'), autoGrow);
    }

    // 事件委托：任何 textarea 输入时自动撑高（含后来动态生成的裁决卡片里的计划字段）
    document.addEventListener('input', function (e) {
        autoGrow(e.target);
    });
    // 换主题/改窗口宽度后每行能容纳的字数变了，需要重算
    window.addEventListener('resize', autoGrowAll);

    /**
     * 把一套「提交体形状」的字段回填到表单：键就是控件的 name。
     *
     * <p>空值一律跳过——宁可留着用户原本写的内容，也不要因为服务端漏返回一个字段就把输入框清空。
     * 草稿（camelCase）与续写（提交体形状）各自映射后都走这里，避免回填逻辑写两份。
     *
     * @returns 实际回填的字段数
     */
    function applyFormValues(values, skipKeys) {
        let applied = 0;
        if (!values) return applied;
        const skip = skipKeys || [];
        Object.keys(values).forEach(function (key) {
            if (skip.indexOf(key) >= 0) return;
            const el = form.elements[key];
            // 没有对应控件的键（如前端未开放的金手指字段）直接跳过：续写时它们由后端从 bible 自行恢复
            if (!el) return;
            const value = values[key];
            if (value === null || value === undefined || String(value).trim() === '') return;
            el.value = value;
            autoGrow(el);
            flashField(el);
            applied++;
        });
        return applied;
    }

    form.addEventListener('submit', function (e) {
        e.preventDefault();
        submitGenerate();
    });

    /** 表单版本：草稿返回时若用户已改表单，忽略旧结果。续写下拉切换不计入。 */
    form.addEventListener('input', function (e) {
        if (e.target.id !== 'resumeStoryDir') generateFormRevision++;
    });
    form.addEventListener('change', function (e) {
        if (e.target.id !== 'resumeStoryDir') generateFormRevision++;
    });

    /**
     * 收集表单 → POST /api/jobs。
     * 抽成独立函数是为了让"作业中断后继续生成"能直接复用同一条提交路径，
     * 而不是把表单收集逻辑抄第二遍（抄一遍就多一处会漂移的地方）。
     */
    function submitGenerate() {
        const data = {};
        const fd = new FormData(form);
        fd.forEach(function (val, key) {
            if (val && val.trim() !== '') {
                // 后端这几项是 Integer/Boolean，别当字符串发过去：
                // checkbox 的默认值是 "on"，Jackson 按 Boolean 解析会直接 400
                if (key === 'chapterCount' || key === 'maxChapterCount' || key === 'cheatUsageInterval') {
                    data[key] = parseInt(val, 10);
                } else if (key === 'hasCheatMechanism') {
                    data[key] = true;
                } else {
                    data[key] = val;
                }
            }
        });
        if (data.resumeStoryDir) {
            delete data.characterDepthMode;
            delete data.openingNotes;
        } else if (!data.characterDepthMode) data.characterDepthMode = 'OFF';
        // 未勾选金手指时，隐藏字段里的残留值不得发出——否则会写出“未声明却有名字”的脏组合
        if (!hasCheatMechanismInput || !hasCheatMechanismInput.checked) {
            delete data.cheatMechanismName;
            delete data.cheatUsageInterval;
        }

        btnSubmit.disabled = true;
        btnCancel.disabled = false;
        jobStatusDiv.classList.remove('hidden');
        hideResumeAction();
        statusDetail.innerHTML = '<div class="status-row"><span class="status-label">状态</span><span>提交中...</span></div>';
        // 进度专属区块随作业一起出现，先重置为空条
        progressCard.classList.remove('hidden');
        renderProgressBar({ status: 'PENDING', currentChapter: null, totalChapters: null });

        fetchJson('/api/jobs', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(data)
        })
        .then(function (job) {
            currentJobId = job.jobId;
            pollFailures = 0;
            saveJobId(job.jobId);
            pollStatus();
            startPolling();
        })
        .catch(function (err) {
            statusDetail.innerHTML = '<div class="status-row"><span class="status-label">错误</span><span>提交失败：' + esc(err.message) + '</span></div>';
            btnSubmit.disabled = false;
            btnCancel.disabled = true;
        });
    }

    btnCancel.addEventListener('click', function () {
        if (!currentJobId) return;
        const jobId = currentJobId;
        // 取消是协作式的：后端置位信号后由 worker 在下一个检查点收敛终态，
        // 正在飞的模型请求无法撤回（单次可达数分钟）。所以按钮必须立刻给出
        // "已受理、正在停"的反馈，否则用户看到的只有按钮变灰，与没反应无异
        btnCancel.disabled = true;
        showToast('取消已受理，正在停止当前步骤…');
        fetchJson('/api/jobs/' + jobId + '/cancel', { method: 'POST' })
        .then(function (job) {
            if (jobId !== currentJobId) return;
            if (job) renderJobStatus(job);
            // 立即拉一次状态：状态已是 CANCELLED（排队期/审批挂起中取消）时马上收尾
            pollStatus();
        })
        .catch(function (err) {
            if (jobId !== currentJobId) return;
            // 受理失败必须把按钮放开，否则用户既停不了作业也没法再点
            btnCancel.disabled = false;
            showToast('取消失败：' + err.message);
        });
    });

    function startPolling() {
        if (pollTimer) return;
        pollTimer = setInterval(pollStatus, 2000);
    }

    function stopPolling() {
        pendingJobPoll = null;
        if (pollTimer) {
            clearInterval(pollTimer);
            pollTimer = null;
        }
    }

    function isTerminal(status) {
        return ['COMPLETED', 'FAILED', 'CANCELLED', 'BUDGET_EXCEEDED', 'PLAN_ADJUSTMENT_REQUIRED', 'PENDING_FINALE_AUDIT'].indexOf(status) >= 0;
    }

    function saveJobId(id) {
        try { localStorage.setItem(JOB_KEY, id); } catch (e) {}
    }

    function clearSavedJobId() {
        try { localStorage.removeItem(JOB_KEY); } catch (e) {}
    }

    function pollStatus() {
        if (!currentJobId || pendingJobPoll?.jobId === currentJobId) return;
        const jobId = currentJobId;
        const request = { jobId: jobId };
        pendingJobPoll = request;
        fetchJson('/api/jobs/' + jobId, { signal: AbortSignal.timeout(10000) })
        .then(function (job) {
            if (jobId !== currentJobId || pendingJobPoll !== request) return;
            pollFailures = 0;
            renderJobStatus(job);
            if (isTerminal(job.status)) {
                currentJobId = null;
                stopPolling();
                clearSavedJobId();
                btnSubmit.disabled = false;
                btnCancel.disabled = true;
                // 刚落盘的故事要能立刻出现在"续写已有故事"下拉里（中断的场景下这尤其重要）
                loadStoryOptions();
            }
        })
        .catch(function (err) {
            if (jobId !== currentJobId || pendingJobPoll !== request) return;
            // 作业已不在内存注册表（后端重启）：清掉本地记录并复位，避免永远空转
            if (err && err.status === 404) {
                stopPolling();
                clearSavedJobId();
                currentJobId = null;
                jobStatusDiv.classList.add('hidden');
                progressCard.classList.add('hidden');
                btnSubmit.disabled = false;
                btnCancel.disabled = true;
                return;
            }
            // 其他失败（500 / 断网 / 网关返回 HTML）此前被静默吞掉：轮询每 2s 继续、
            // 连续失败 5 次后停轮询并复位。
            pollFailures++;
            if (pollFailures >= 5) {
                stopPolling();
                btnSubmit.disabled = false;
                btnCancel.disabled = true;
                statusDetail.innerHTML = '<div class="status-row"><span class="status-label">错误</span><span>'
                    + esc('作业状态查询持续失败：' + (err && err.message ? err.message : '网络不可达'))
                    + '</span></div>';
                showToast('作业状态查询失败，已停止轮询；可刷新页面或点「继续生成」接着写');
            }
        })
        .finally(function () {
            if (pendingJobPoll === request) pendingJobPoll = null;
        });
    }

    /** 刷新页面后恢复进行中的作业：裁决等待窗口可达数小时，不能因为一次 F5 就把作业"弄丢" */
    function restoreJob() {
        let saved = null;
        try { saved = localStorage.getItem(JOB_KEY); } catch (e) {}
        if (!saved) return;
        currentJobId = saved;
        jobStatusDiv.classList.remove('hidden');
        progressCard.classList.remove('hidden');
        btnSubmit.disabled = true;
        btnCancel.disabled = false;
        renderProgressBar({ status: 'PENDING', currentChapter: null, totalChapters: null });
        progressMetaEl.textContent = '正在恢复作业状态...';
        pollStatus();
        startPolling();
    }

    function renderJobStatus(job) {
        // 进度条在专属区块渲染（#progress-card），作业状态卡只放文本信息
        renderProgressBar(job);
        const lines = [];
        lines.push(row('状态', statusBadge(job.status)));
        if (job.storyDirName) lines.push(row('故事目录', job.storyDirName));
        const completion = { STORY_COMPLETED: '已通过终审', STORY_FORCE_CLOSED: '到限或返工耗尽（未通过终审）',
            PENDING_FINALE_AUDIT: '终审待核，已停止续写' }[job.completionState || job.currentStage];
        if (completion) lines.push(row('全书状态', esc(completion)));
        if (job.finaleNote) lines.push(row('终审说明', esc(job.finaleNote)));
        if (job.tokensUsed != null) lines.push(row('用量', esc(String(job.tokensUsed)) + ' tokens'));
        if (job.planTokensUsed > job.tokensUsed) lines.push(row('含前批累计', esc(String(job.planTokensUsed)) + ' tokens'));
        if (job.budgetExceeded) lines.push(row('预算', '达到上限，已停止生成'));
        if (job.autoContinueReason) lines.push(row('自动续批', esc(job.autoContinueReason)));
        if (job.currentStage) lines.push(row('阶段', esc(job.currentStage)));
        if (job.errorMessage) {
            const paused = job.status === 'PLAN_ADJUSTMENT_REQUIRED';
            lines.push(row(paused ? '待续原因' : '错误', paused ? esc(job.errorMessage)
                : '<span class="error-text">' + esc(job.errorMessage) + '</span>'));
        }
        if (job.chapterDurations && Object.keys(job.chapterDurations).length > 0) {
            const durs = Object.entries(job.chapterDurations).map(function (e) {
                return '第' + e[0] + '章: ' + (e[1] / 1000).toFixed(1) + 's';
            }).join('，');
            lines.push(row('耗时', durs));
        }
        statusDetail.innerHTML = lines.join('');
        // 中断（失败/取消）时给出"接着往下写"的入口
        renderResumeAction(job);
        // 批末体检随轮询更新（每批结束出现；无体检报告时隐藏）
        renderHealthReport(job.healthReport);
    }

    function statusBadge(status) {
        const colors = {
            'PENDING': '#8b93a7',
            'RUNNING': '#7dd3fc',
            'CANCELLING': '#fbbf24',
            'COMPLETED': '#34d399',
            'FAILED': '#f87171',
            'CANCELLED': '#fbbf24'
        };
        const names = { CANCELLING: '停止中', COMPLETED: '批次已完成', BUDGET_EXCEEDED: '预算已耗尽',
            PLAN_ADJUSTMENT_REQUIRED: '计划待调整', PENDING_FINALE_AUDIT: '终审待核' };
        const color = colors[status] || '#8b93a7';
        const label = names[status] ? names[status] + ' (' + status + ')' : status;
        return '<span style="color:' + color + ';font-weight:600">' + esc(label) + '</span>';
    }

    function row(label, value) {
        return '<div class="status-row"><span class="status-label">' + label + '</span><span>' + value + '</span></div>';
    }

    // ===== 续写已有故事（把中断的作业接着写完） =====
    // 后端要的是整套 11 个字段（ValidateUserInputNode 对它们做全非空校验），而这些设定在服务端
    // 唯一被持久化下来的地方就是 story-bible.txt（story-meta 只存总章数）。
    // 所以"继续"= 挑一个已有故事 → 取回它的设定与"已经写到第几章" → 回填表单 → 照常提交
    // （带上 resumeStoryDir 后端就从末章往后续写，已落盘章节一律不重写）。

    const resumeSelect = document.getElementById('resumeStoryDir');
    const resumeHintDiv = document.getElementById('resume-hint');
    const btnReloadStories = document.getElementById('btn-reload-stories');
    const resumeAction = document.getElementById('resume-action');
    const resumeActionHint = document.getElementById('resume-action-hint');
    const btnResumeFailed = document.getElementById('btn-resume-failed');

    /** 最近一次中断作业的故事目录，"继续生成"按钮据此续写 */
    let interruptedStoryDir = null;

    /**
     * 用户为新书选择的人物深度模式。
     *
     * 为什么单独记一份：续写时下拉框会被置空并显示"本书当前：X"，若不记住用户原来的选择，
     * 切回"新建故事"就只能落回 OFF——那不是用户选的，是被展示逻辑冲掉的。
     */
    let newStoryDepthMode = 'OFF';
    const depthModeInput = document.getElementById('characterDepthMode');
    if (depthModeInput) {
        // 浏览器可能恢复上次的 select 值；以它为准，别让本变量一上来就把它冲掉。
        if (['OFF', 'OBSERVE', 'APPLY'].indexOf(depthModeInput.value) >= 0) newStoryDepthMode = depthModeInput.value;
        depthModeInput.addEventListener('change', function () {
            // 只有用户主动改"新建故事"的下拉才更新；续写期间该控件已 disabled，不会触发。
            if (!resumeSelect.value) newStoryDepthMode = depthModeInput.value || 'OFF';
        });
    }

    function renderResumeHint(message, ok) {
        if (!message) {
            resumeHintDiv.classList.add('hidden');
            resumeHintDiv.textContent = '';
            return;
        }
        resumeHintDiv.classList.remove('hidden');
        resumeHintDiv.classList.toggle('resume-hint-ok', ok === true);
        resumeHintDiv.classList.toggle('resume-hint-error', ok === false);
        resumeHintDiv.textContent = message;
    }

    function hideResumeAction() {
        resumeAction.classList.add('hidden');
        interruptedStoryDir = null;
    }

    /**
     * 中断后的续写入口，刻意放在作业状态卡里：用户刚看到失败，入口就在眼前，
     * 不用跑去故事库里翻，也不用记住目录名。
     */
    function renderResumeAction(job) {
        const paused = job.status === 'PLAN_ADJUSTMENT_REQUIRED';
        const interrupted = !job.completionState && isTerminal(job.status)
                && (paused || job.status === 'FAILED' || job.status === 'CANCELLED' || job.status === 'BUDGET_EXCEEDED' || job.budgetExceeded);
        if (!interrupted || !job.storyDirName) {
            hideResumeAction();
            return;
        }
        interruptedStoryDir = job.storyDirName;
        if (paused) {
            const saved = Math.max(0, ...Object.keys(job.chapterDurations || {}).map(Number));
            const progress = saved > 0 ? '已保存至第 ' + saved + ' 章。' : '本批未新增正式章节。';
            resumeActionHint.textContent = progress + '请先查看待续原因。继续生成会从最后提交处重新规划，未提交的草稿不会自动发布。';
            resumeAction.classList.remove('hidden');
            return;
        }
        // 已落盘章数以 chapterDurations 为准：规划期取消时 currentChapter 已是 1 但正文一章没写，
        // 按 currentChapter 提示"已推进到第 1 章"会把"零章落盘"说成"写了一章"
        const doneChapters = job.chapterDurations ? Object.keys(job.chapterDurations).length : 0;
        const at = doneChapters > 0
                ? '本次已落盘 ' + doneChapters + ' 章' : '本次未新增章节（规划阶段中断）';
        resumeActionHint.textContent = '「' + job.storyDirName + '」这次没写完（' + at + '）。'
                + '续写会从该故事已落盘的最后一章接着往后写（已落盘章节不会重写）；'
                + '若表单已被清空，会先把该故事的设定载回来。';
        resumeAction.classList.remove('hidden');
    }

    /** 拉取故事列表填充下拉；尽量保留当前选中项（刷新列表不该把用户选的那条跳掉） */
    function loadStoryOptions() {
        const keep = resumeSelect.value;
        return fetchJson('/api/stories')
        .then(function (stories) {
            resumeSelect.innerHTML = '';
            resumeSelect.appendChild(new Option('（新建故事 · 不续写）', ''));
            Array.prototype.forEach.call(stories || [], function (story) {
                const label = (story.novelTitle || story.storyDirName)
                        + '（已 ' + story.chapterCount + ' 章）'
                        + (story.activeJob ? ' · 生成中' : '');
                resumeSelect.appendChild(new Option(label, story.storyDirName));
            });
            resumeSelect.value = keep;
            return stories;
        })
        .catch(function () {
            // 列表拉不到不影响"新建故事"，静默降级即可
        });
    }

    /** 载入某个故事的设定；resolve(true) 表示可以接着提交 */
    function loadResume(storyDirName) {
        syncGenerateCharacterMode(null, true);
        const request = ++resumeRequest;
        const revision = generateFormRevision;
        renderResumeHint('正在读取「' + storyDirName + '」的设定…', null);
        return fetchJson('/api/stories/' + encodeURIComponent(storyDirName) + '/resume')
        .then(function (info) {
            if (request !== resumeRequest || resumeSelect.value !== storyDirName) return false;
            syncGenerateCharacterMode(info.characterDepthMode);
            if (revision !== generateFormRevision) {
                renderResumeHint('读取期间表单已修改，未覆盖当前内容。请重新选择此故事读取完整设定后再提交。', false);
                return false;
            }
            // chapterCount 不回填：后端固定给 DEFAULT_RESUME_BATCH_SIZE=5（“这次写几章”是用户自己的选择），
            // 无差别回填会把用户刚改的 20 静默改回 5。
            // 金手指三件套也不走 applyFormValues：checkbox 只设 value 不设 checked，必须显式回填
            const setting = info.setting || {};
            const applied = applyFormValues(setting,
                    ['chapterCount', 'characterDepthMode', 'hasCheatMechanism', 'cheatMechanismName', 'cheatUsageInterval']);
            if (hasCheatMechanismInput) {
                hasCheatMechanismInput.checked = Boolean(setting.hasCheatMechanism);
                const nameInput = form.elements['cheatMechanismName'];
                const intervalInput = form.elements['cheatUsageInterval'];
                if (nameInput && setting.cheatMechanismName) nameInput.value = setting.cheatMechanismName;
                if (intervalInput && setting.cheatUsageInterval != null) {
                    intervalInput.value = setting.cheatUsageInterval;
                }
                setCheatEditingEnabled(false);   // 续写：以 story-bible 固化为准
            }
            let message = (info.latestChapterNo
                    ? '已有 ' + info.existingChapterCount + ' 章，将从第 ' + info.nextChapterNo + ' 章接着写'
                    : '该故事还没有落盘章节，将从第 1 章开始')
                    + '；设定已载入 ' + applied + ' 项';
            if (info.characterDepthMode) {
                message += '\n人物决策设计：续写沿用本书 ' + info.characterDepthMode
                        + (info.characterProfilesRevision ? '（档案 ' + info.characterProfilesRevision.slice(0, 8) + '）' : '（无档案）');
            }
            const missing = info.missingFields || [];
            if (missing.length > 0) {
                // 入参校验是一条 or 链、不报具体字段，只能在这里点名，
                // 否则用户提交后只看到一句笼统的失败，完全不知道该补什么
                message += '\n注意：bible 里缺少「' + missing.join('、') + '」，请手动补齐后再提交';
            }
            renderResumeHint(message, missing.length === 0);
            return true;
        })
        .catch(function (err) {
            if (request !== resumeRequest || resumeSelect.value !== storyDirName) return false;
            syncGenerateCharacterMode();
            renderResumeHint('读取失败：' + err.message, false);
            return false;
        });
    }

    /** 续写时显示书级模式，新建时恢复用户选择。 */
    function syncGenerateCharacterMode(mode, loading = false) {
        const input = document.getElementById('characterDepthMode');
        const hint = document.getElementById('generate-character-mode-hint');
        if (!input || !hint) return;
        const continuing = !!resumeSelect.value;
        input.disabled = continuing;
        if (!continuing) {
            // 新建故事：恢复成普通可编辑下拉。回填用户上次为新书选的值（切去看续写再切回来
            // 不该把他的选择抹成 OFF），默认 OFF。
            input.value = newStoryDepthMode;
            hint.textContent = '新书默认 OFF。APPLY 允许自动建档，可能增加模型调用；因果核验是独立开关。';
            return;
        }
        const known = ['OFF', 'OBSERVE', 'APPLY'].indexOf(mode) >= 0;
        input.value = known ? mode : '';
        if (known) {
            hint.textContent = '续写将沿用本书的 ' + mode + ' 模式。可在书内高级设置中变更。';
        } else {
            hint.textContent = loading ? '正在读取本书的人物模式…' : '本书人物模式未知。';
        }
    }
    resumeSelect.addEventListener('change', function () {
        const storyDirName = resumeSelect.value;
        // 切换故事后，上一本的草稿保留项、迟到响应和额外要求都不再适用。
        clearSettingDraftContext();
        generateFormRevision++;
        if (!storyDirName) {
            renderResumeHint(null);
            setCheatEditingEnabled(true);   // 切回“新建故事”：金手指三件套恢复可编辑
            syncGenerateCharacterMode();
            return;
        }
        loadResume(storyDirName);
    });

    btnReloadStories.addEventListener('click', function (e) {
        // 按钮挂在 label 里，不拦的话点击会顺带把焦点丢给下拉
        e.preventDefault();
        e.stopPropagation();
        loadStoryOptions();
    });

    btnResumeFailed.addEventListener('click', function () {
        const storyDirName = interruptedStoryDir;
        if (!storyDirName) return;
        resumeSelect.value = storyDirName;
        if (String(form.elements['novel_title'].value || '').trim() === '') {
            // 表单已被清空（比如关机重开）→ 先取回设定再提交，否则必撞"全字段非空"校验
            loadResume(storyDirName).then(function (ok) {
                if (ok) submitGenerate();
            });
            return;
        }
        submitGenerate();
    });

    loadStoryOptions();
    // 运行观测卡在生成页，首屏即加载（观测接口 fail-soft，读不到只是空统计）
    loadMetrics();

    // ===== 一键生成设定集（草稿：只给题材 → 整套字段） =====
    // 后端 /api/setting-draft 是同步的单次 LLM 调用、零落盘副作用；结果只回填表单，
    // 用户改完 / 重生成完之后，仍然走 /api/jobs 提交。
    // 字段名与后端 SettingDraftResponseDTO 的 schema 一致（camelCase），这里统一做一次到表单控件的映射。

    /** 草稿字段 → 表单控件 id。totalChapters 落到 maxChapterCount（全书总章数，首批提交后即 sticky 固化） */
    const DRAFT_FIELD_INPUTS = {
        novelTitle: 'novel_title',
        style: 'style',
        worldSetting: 'worldSetting',
        perspective: 'perspective',
        targetAudience: 'targetAudience',
        tone: 'tone',
        protagonist: 'protagonist',
        outline: 'outline',
        chapterGoal: 'chapterGoal',
        totalChapters: 'maxChapterCount'
    };

    /** 可作为「用户已定偏好」上报的字段；其余字段只能通过 targets / previous 表达 */
    const DRAFT_PINNABLE = ['style', 'targetAudience', 'tone', 'perspective'];
    // 只有用户点击保留控件才形成精确保留；AI 回填和手动编辑都不会自动加锁。
    const draftLockedFields = new Set();
    const draftAiAppliedFields = new Set();

    const THEME_PRESETS = [
        '都市异能', '玄幻修真', '魔法奇幻', '武侠江湖', '悬疑推理', '刑侦犯罪', '甜宠言情', '校园青春',
        '星际科幻', '科幻末世', '末世废土', '无限流', '都市现实', '架空历史', '战争群像', '游戏电竞',
        '体育竞技', '种田美食', '职业职场', '娱乐圈', '远行探险'
    ];

    const FIELD_LABELS = {
        novelTitle: '书名', style: '风格', worldSetting: '世界观', perspective: '视角',
        targetAudience: '目标人群', tone: '基调', protagonist: '主人公',
        outline: '故事大纲', chapterGoal: '章节目标', totalChapters: '总章数'
    };

    const themePresetsDiv = document.getElementById('theme-presets');
    const draftHintsInput = document.getElementById('draft-hints');
    const draftStatusDiv = document.getElementById('draft-status');
    const btnDraftAll = document.getElementById('btn-draft-all');
    const btnDraftOutline = document.getElementById('btn-draft-outline');
    const themeInput = document.getElementById('theme');

    let draftTimer = null;
    let settingDraftRequest = 0;

    function clearSettingDraftContext() {
        settingDraftRequest++;
        stopDraftStatus();
        draftLockedFields.clear();
        draftAiAppliedFields.clear();
        draftHintsInput.value = '';
        document.querySelectorAll('.draft-lock-btn').forEach(function (button) {
            button.setAttribute('aria-pressed', 'false');
            button.classList.remove('active');
            button.textContent = '保留此项';
        });
        renderDraftStatus(null);
        highlightActivePreset();
    }

    function fieldInput(key) {
        return document.getElementById(DRAFT_FIELD_INPUTS[key]);
    }

    function flashField(el) {
        if (!el || !el.classList) return;
        el.classList.remove('field-flash');
        // 强制一次重排：否则连续给同一个元素加同一个 class 不会重放动画
        void el.offsetWidth;
        el.classList.add('field-flash');
    }

    function renderThemePresets() {
        themePresetsDiv.innerHTML = '';
        THEME_PRESETS.forEach(function (theme) {
            const chip = document.createElement('button');
            chip.type = 'button';
            chip.className = 'draft-preset';
            chip.textContent = theme;
            chip.addEventListener('click', function () {
                themeInput.value = theme;
                flashField(themeInput);
                highlightActivePreset();
                draftHintsInput.focus();
            });
            themePresetsDiv.appendChild(chip);
        });
        highlightActivePreset();
    }

    function highlightActivePreset() {
        const current = String(themeInput.value || '').trim();
        Array.prototype.forEach.call(themePresetsDiv.children, function (chip) {
            chip.classList.toggle('active', chip.textContent === current);
        });
    }

    /** 表单现值 → 后端 previous（键同 schema）：既是"锁定字段的取值来源"，也是"本轮必须与它不同"的对照 */
    function collectDraftPrevious() {
        const previous = {};
        Object.keys(DRAFT_FIELD_INPUTS).forEach(function (key) {
            const el = fieldInput(key);
            const value = el ? String(el.value || '').trim() : '';
            if (value !== '' || draftLockedFields.has(key)) previous[key] = value;
        });
        return previous;
    }

    /** 首次手填偏好可以约束构思；AI 回填的偏好只有明确保留才再次上报。 */
    function collectPinnedFields(targets) {
        const pinned = {};
        DRAFT_PINNABLE.forEach(function (key) {
            if ((targets && targets.indexOf(key) >= 0)
                    || (draftAiAppliedFields.has(key) && !draftLockedFields.has(key))) {
                // 本次要重写它，就绝不能再声称"用户已定"——显式置 null 而不是省略该键，
                // 否则 prompt 里同一字段会既被要求保持、又被要求改写
                pinned[key] = null;
                return;
            }
            const el = fieldInput(key);
            const value = el ? String(el.value || '').trim() : '';
            pinned[key] = value === '' ? null : value;
        });
        return pinned;
    }

    function setDraftBusy(busy) {
        btnDraftAll.disabled = busy;
        btnDraftOutline.disabled = busy;
        Array.prototype.forEach.call(document.querySelectorAll('.regen-btn, .draft-lock-btn'), function (btn) {
            btn.disabled = busy;
        });
    }

    function renderDraftStatus(message, ok) {
        if (!message) {
            draftStatusDiv.classList.add('hidden');
            draftStatusDiv.textContent = '';
            return;
        }
        draftStatusDiv.classList.remove('hidden');
        draftStatusDiv.classList.toggle('has-config', ok === true);
        draftStatusDiv.classList.toggle('draft-status-error', ok === false);
        draftStatusDiv.textContent = message;
    }

    /** 单次调用可能等 20-60 秒，给个秒表比只显示"加载中"有用得多 */
    function startDraftStatus(what) {
        const startedAt = Date.now();
        setDraftBusy(true);
        const tick = function () {
            const sec = Math.round((Date.now() - startedAt) / 1000);
            renderDraftStatus('正在' + what + '…已等待 ' + sec + ' 秒（单次模型调用，通常 20-60 秒）', null);
        };
        tick();
        draftTimer = setInterval(tick, 1000);
    }

    function stopDraftStatus() {
        if (draftTimer) {
            clearInterval(draftTimer);
            draftTimer = null;
        }
        setDraftBusy(false);
    }

    /**
     * 请求设定集草稿。
     * @param targets 要重生成的字段；null/空数组 = 全部重生成
     */
    function requestSettingDraft(targets) {
        const theme = String(themeInput.value || '').trim();
        if (theme === '') {
            renderDraftStatus('请先在下方「题材」栏填一个题材，或点上面任一常用题材', false);
            themeInput.focus();
            return;
        }

        const isFull = !targets || targets.length === 0;
        const conflicts = isFull ? [] : targets.filter(function (key) { return draftLockedFields.has(key); });
        if (conflicts.length) {
            renderDraftStatus('无法重生成已保留的字段：' + conflicts.map(function (key) {
                return FIELD_LABELS[key] || key;
            }).join('、') + '。请先取消「保留此项」。', false);
            return;
        }
        if (isFull && draftLockedFields.size === Object.keys(DRAFT_FIELD_INPUTS).length) {
            renderDraftStatus('全部字段均已保留，无需调用 AI；要重新构思请先取消部分「保留此项」。', true);
            return;
        }
        const pinned = collectPinnedFields(targets);
        const previous = collectDraftPrevious();
        // 首次/手填偏好由独立字段表达，不冒充上一版机器内容；单字段仍传完整非目标旧值。
        if (isFull) DRAFT_PINNABLE.forEach(function (key) {
            if (pinned[key] && !draftLockedFields.has(key)) delete previous[key];
        });
        const body = {
            theme: theme,
            extraHints: String(draftHintsInput.value || '').trim() || null,
            targets: targets && targets.length ? targets : null,
            lockedFields: Array.from(draftLockedFields),
            previous: Object.keys(previous).length ? previous : null
        };
        Object.assign(body, pinned);
        const request = ++settingDraftRequest;
        const revision = generateFormRevision;
        const storyDir = resumeSelect.value;

        stopDraftStatus();
        startDraftStatus(isFull ? '构思整份设定集'
                : '重写' + targets.map(function (k) { return FIELD_LABELS[k] || k; }).join('、'));

        fetchJson('/api/setting-draft', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        })
        .then(function (draft) {
            if (request !== settingDraftRequest || storyDir !== resumeSelect.value) return;
            stopDraftStatus();
            if (revision !== generateFormRevision) {
                renderDraftStatus('草稿返回时表单已修改，已忽略旧结果；当前内容保持不变。', false);
                return;
            }
            const applied = applyDraft(draft, targets);
            renderDraftStatus('已回填 ' + applied + ' 个字段'
                    + (isFull ? '（可以直接改，也可以点任意字段旁的 ↻ 单独重生成）' : '')
                    + (draft.rationale ? '\nAI 的取舍说明：' + draft.rationale : ''), true);
        })
        .catch(function (err) {
            if (request !== settingDraftRequest || storyDir !== resumeSelect.value) return;
            stopDraftStatus();
            renderDraftStatus('生成失败：' + err.message, false);
        });
    }

    /**
     * 回填表单。
     * 只回填"本次要求重生成"的字段（targets 为空即全部），且空值一律跳过——
     * 宁可留着用户原本写的内容，也不要因为后端漏返回一个字段就把输入框清空。
     */
    function applyDraft(draft, targets) {
        const only = Array.isArray(draft.regenerated) ? draft.regenerated
                : (targets && targets.length ? targets : null);
        const values = {};
        Object.keys(DRAFT_FIELD_INPUTS).forEach(function (key) {
            if ((only && only.indexOf(key) < 0) || draftLockedFields.has(key)) return;
            if (draft[key] != null && String(draft[key]).trim() !== '') {
                values[DRAFT_FIELD_INPUTS[key]] = draft[key];
            }
        });
        const applied = applyFormValues(values);
        Object.keys(DRAFT_FIELD_INPUTS).forEach(function (key) {
            if (Object.prototype.hasOwnProperty.call(values, DRAFT_FIELD_INPUTS[key])) draftAiAppliedFields.add(key);
        });
        if (applied > 0) highlightActivePreset();
        return applied;
    }

    btnDraftAll.addEventListener('click', function () {
        const existing = collectDraftPrevious();
        // 总章数不算"已有创作内容"，不该因为它非空就弹覆盖确认
        delete existing.totalChapters;
        draftLockedFields.forEach(function (key) { delete existing[key]; });
        if (Object.keys(existing).length > 0
                && !window.confirm('这会用新的一版覆盖未保留的已有内容（题材、额外要求与「保留此项」除外）。继续？')) {
            return;
        }
        requestSettingDraft(null);
    });

    btnDraftOutline.addEventListener('click', function () {
        requestSettingDraft(['outline']);
    });

    draftHintsInput.addEventListener('input', function () { generateFormRevision++; });
    themeInput.addEventListener('input', function () {
        generateFormRevision++;
        highlightActivePreset();
    });

    /** 给每个可重生成字段的 label 挂一个 ↻：点它只换这一个字段，其余字段由后端锁定不变 */
    function mountRegenButtons() {
        Object.keys(DRAFT_FIELD_INPUTS).forEach(function (key) {
            const el = fieldInput(key);
            if (!el) return;
            const label = document.querySelector('label[for="' + el.id + '"]');
            if (!label) return;
            const btn = document.createElement('button');
            btn.type = 'button';
            btn.className = 'regen-btn';
            btn.dataset.field = key;
            btn.textContent = '↻';
            btn.title = '只重新生成「' + (FIELD_LABELS[key] || key) + '」，其余字段保持当前内容';
            btn.addEventListener('click', function (e) {
                // 按钮挂在 label 里，不拦的话点击会顺带把焦点丢给输入框
                e.preventDefault();
                e.stopPropagation();
                requestSettingDraft([key]);
            });
            label.appendChild(btn);

            const lockBtn = document.createElement('button');
            lockBtn.type = 'button';
            lockBtn.className = 'draft-lock-btn';
            lockBtn.dataset.field = key;
            lockBtn.textContent = '保留此项';
            lockBtn.setAttribute('aria-pressed', 'false');
            lockBtn.title = '明确保留「' + (FIELD_LABELS[key] || key) + '」的当前内容，整份重生时也不覆盖';
            lockBtn.addEventListener('click', function (e) {
                e.preventDefault();
                e.stopPropagation();
                if (draftLockedFields.has(key)) draftLockedFields.delete(key);
                else draftLockedFields.add(key);
                const locked = draftLockedFields.has(key);
                lockBtn.setAttribute('aria-pressed', String(locked));
                lockBtn.classList.toggle('active', locked);
                lockBtn.textContent = locked ? '已保留' : '保留此项';
            });
            label.appendChild(lockBtn);
            el.addEventListener('input', function () {
                // 用户可重新表达偏好，但编辑本身仍不等于「精确保留」。
                generateFormRevision++;
                draftAiAppliedFields.delete(key);
            });
        });
    }

    renderThemePresets();
    mountRegenButtons();

    // ===== 故事库 =====
    const storiesDiv = document.getElementById('stories');
    const libraryList = document.getElementById('library-list');
    const chapterListDiv = document.getElementById('chapter-list');
    const chaptersDiv = document.getElementById('chapters');
    const chapterViewDiv = document.getElementById('chapter-view');
    const workbenchMetrics = document.getElementById('workbench-metrics');
    const storyOverviewIntro = document.getElementById('story-overview-intro');
    const workbenchTitle = document.getElementById('workbench-title');
    const chapterViewTitle = document.getElementById('chapter-view-title');
    const chapterListTitle = document.getElementById('chapter-list-title');

    document.getElementById('btn-back-chapters').addEventListener('click', function () {
        if (!isBookChapterVisible() || chapterSaving || (bookWorkspace && bookWorkspace.isBusy())) return;
        const edited = !contentEdit.classList.contains('hidden');
        const changed = chapterHasUnsavedEdits || (edited && chapterSnapshotOnEnter != null
                && contentEdit.innerText !== chapterSnapshotOnEnter);
        if (changed && !window.confirm('返回章节目录将丢弃本章未保存的修改，继续？')) return;
        ++storyViewToken;
        ++chapterOperationToken;
        clearBookTransientUi();
        currentChapterNo = null;
        currentChapterRevision = null;
        chapterRevisionConflict = false;
        btnReloadChapter.classList.add('hidden');
        chapterHasUnsavedEdits = false;
        chapterSnapshotOnEnter = null;
        chapterViewDiv.classList.remove('editing');
        contentEdit.classList.add('hidden');
        contentReadonly.classList.remove('hidden');
        contentReadonly.classList.remove('conflict-latest');
        btnEdit.classList.remove('hidden');
        btnSave.classList.add('hidden');
        btnSaveRebuild.classList.add('hidden');
        btnCancelEdit.classList.add('hidden');
        saveResult.classList.add('hidden');
        // 回目录即离开这一章：定位卡片与高亮一起收掉
        clearChapterLocate();
        chapterViewDiv.classList.add('hidden');
        chapterListDiv.classList.remove('hidden');
        syncBookNavigation();
    });

    document.getElementById('btn-refresh-workbench').addEventListener('click', function () {
        if (currentStoryDir) loadWorkbench(currentStoryDir);
    });

    const btnEdit = document.getElementById('btn-edit');
    const btnSave = document.getElementById('btn-save');
    const btnSaveRebuild = document.getElementById('btn-save-rebuild');
    const btnReloadChapter = document.getElementById('btn-reload-chapter');
    const btnCancelEdit = document.getElementById('btn-cancel-edit');
    const btnRebuildMemory = document.getElementById('btn-rebuild-memory');
    const contentReadonly = document.getElementById('chapter-content-readonly');
    const contentEdit = document.getElementById('chapter-content-edit');
    const saveResult = document.getElementById('save-result');
    let currentChapterNo = null;
    let currentChapterRevision = null;
    let chapterRevisionConflict = false;
    let chapterSaving = false;
    /** 保存/重建操作标识：旧章节的慢响应不得改写新章节的状态或提示。 */
    let chapterOperationToken = 0;
    let chapterSequence = [];
    const btnPrevChapter = document.getElementById('btn-prev-chapter');
    const btnNextChapter = document.getElementById('btn-next-chapter');
    const chapterNav = document.getElementById('chapter-navigation');
    const chapterJumpInput = document.getElementById('chapter-jump-input');
    const btnJumpChapter = document.getElementById('btn-jump-chapter');
    const chapterJumpHint = document.getElementById('chapter-jump-hint');
    /** 跳转提示的自动消失计时器：连续输错时只保留最后一次提示 */
    let chapterJumpHintTimer = 0;
    // 来源定位卡片（从创作管理跳转过来时填写）
    const chapterIssueContext = document.getElementById('chapter-issue-context');
    const chapterIssueTitle = document.getElementById('chapter-issue-title');
    const chapterIssueState = document.getElementById('chapter-issue-state');
    const chapterIssueDescription = document.getElementById('chapter-issue-description');
    const chapterIssueEvidence = document.getElementById('chapter-issue-evidence');
    const btnLocatePrev = document.getElementById('btn-locate-prev');
    const btnLocateNext = document.getElementById('btn-locate-next');
    const btnLocateRetry = document.getElementById('btn-locate-retry');
    const btnLocateEdit = document.getElementById('btn-locate-edit');
    const btnLocateClose = document.getElementById('btn-locate-close');

    function isBookLibraryVisible() {
        return !!currentStoryDir && document.getElementById('tab-library').classList.contains('active')
            && !document.getElementById('book-workspace').classList.contains('hidden');
    }

    function isBookChapterVisible() {
        return isBookLibraryVisible() && !document.getElementById('book-panel-chapters').classList.contains('hidden')
            && !chapterViewDiv.classList.contains('hidden');
    }

    /** 跳转提示：浮在底栏上方，不改变底栏高度（否则翻页时整条栏会上下跳） */
    function showChapterJumpHint(message) {
        if (!chapterJumpHint) return;
        chapterJumpHint.textContent = message;
        chapterJumpHint.classList.remove('hidden');
        if (chapterJumpHintTimer) clearTimeout(chapterJumpHintTimer);
        chapterJumpHintTimer = setTimeout(function () {
            chapterJumpHintTimer = 0;
            chapterJumpHint.classList.add('hidden');
        }, 4000);
    }

    function clearChapterJumpHint() {
        if (chapterJumpHintTimer) { clearTimeout(chapterJumpHintTimer); chapterJumpHintTimer = 0; }
        if (!chapterJumpHint) return;
        chapterJumpHint.classList.add('hidden');
        chapterJumpHint.textContent = '';
        chapterJumpInput.classList.remove('invalid');
    }

    function hideChapterNav() {
        chapterNav.classList.add('hidden');
        btnPrevChapter.classList.add('hidden');
        btnNextChapter.classList.add('hidden');
        clearChapterJumpHint();
    }

    /**
     * 章节导航唯一驱动点：显隐与置灰都在这里算，别处不要再单独写 disabled。
     *
     * 首尾章是「置灰」而不是「隐藏」：按钮一旦消失，底栏宽度就变，翻页时整条栏会左右抖。
     */
    function updateChapterNavigation() {
        var index = chapterSequence.indexOf(currentChapterNo);
        var visible = isBookChapterVisible() && chapterSequence.length > 1;
        var hasPrev = index > 0;
        var hasNext = index >= 0 && index < chapterSequence.length - 1;
        btnPrevChapter.classList.toggle('hidden', !visible);
        btnNextChapter.classList.toggle('hidden', !visible);
        btnPrevChapter.disabled = chapterSaving || !hasPrev;
        btnNextChapter.disabled = chapterSaving || !hasNext;
        // 输入框始终显示当前章号，读者一眼知道自己在哪；保存/重建期间一并禁用
        if (chapterJumpInput) {
            var focused = document.activeElement === chapterJumpInput;
            // 正在输入时不要覆盖用户键入的值，只在失焦态回填当前章号
            if (!focused) chapterJumpInput.value = currentChapterNo == null ? '' : String(currentChapterNo);
            chapterJumpInput.disabled = chapterSaving || !visible;
        }
        if (btnJumpChapter) btnJumpChapter.disabled = chapterSaving || !visible;
        if (!visible) clearChapterJumpHint();
        chapterNav.classList.toggle('hidden', !visible);
    }

    function syncChapterOperationControls() {
        if (bookWorkspace) bookWorkspace.sync();
        // 章节导航的 disabled 由 updateChapterNavigation 统一算（保存中 + 首尾章），这里不重复写，
        // 否则两处互相覆盖会出现「保存完了按钮还是灰的」。
        syncBookNavigation();
        btnEdit.disabled = chapterSaving;
        btnSave.disabled = chapterSaving;
        btnSaveRebuild.disabled = chapterSaving;
        btnCancelEdit.disabled = chapterSaving;
        btnRebuildMemory.disabled = chapterSaving;
    }

    function setChapterSaving(saving) {
        chapterSaving = saving;
        syncChapterOperationControls();
    }

    function syncBookLayout() {
        if (!isBookLibraryVisible()) return;
        const workspace = document.getElementById('book-workspace');
        const left = Math.max(0, workspace.getBoundingClientRect().left);
        workspace.style.setProperty('--book-page-gutter', left + 'px');
        const helpButton = document.getElementById('btn-help').getBoundingClientRect();
        const railSpace = Math.max(0, window.innerHeight - helpButton.top + 10);
        workspace.style.setProperty('--book-bookmark-bottom', railSpace + 'px');
    }

    function syncBookNavigation() {
        document.documentElement.classList.toggle('book-library-active', document.getElementById('tab-library').classList.contains('active'));
        const busy = chapterSaving || !!(bookWorkspace && bookWorkspace.isBusy());
        const backStories = document.getElementById('btn-back-stories');
        const backChapters = document.getElementById('btn-back-chapters');
        backStories.classList.toggle('hidden', !isBookLibraryVisible());
        backChapters.classList.toggle('hidden', !isBookChapterVisible());
        backStories.disabled = busy;
        backChapters.disabled = busy;
        syncBookLayout();
        updateChapterNavigation();
        if (!isBookChapterVisible()) clearBookTransientUi();
    }

    function clearBookTransientUi() {
        resetSegmentSelection();
        closeSegmentDialog();
        segmentOriginal.textContent = '';
        segmentEdited.textContent = '';
        segmentNote.textContent = '';
        btnSegmentApply.disabled = true;
        var selection = window.getSelection();
        if (selection && selection.removeAllRanges) selection.removeAllRanges();
        hideChapterNav();
    }

    function isOpenChapter(storyDir, chapterNo) {
        return currentStoryDir === storyDir && currentChapterNo === chapterNo
            && !chapterViewDiv.classList.contains('hidden');
    }

    /** 切章前置闸门：正文编辑和未保存的段落改写都必须先处理。 */
    function chapterSwitchBlocked(staysOnChapter = false) {
        if (chapterSaving) {
            showToast('章节保存或记忆重建中，请等待完成后再切换');
            return true;
        }
        if (chapterViewDiv.classList.contains('editing')) {
            showToast('请先保存或取消当前编辑');
            return true;
        }
        if (!staysOnChapter && chapterHasUnsavedEdits) {
            showToast('本章有未保存的段落改动，请先保存，或返回目录时确认丢弃');
            return true;
        }
        return false;
    }

    function navigateChapter(direction) {
        var index = chapterSequence.indexOf(currentChapterNo);
        var targetIndex = index + direction;
        if (index < 0 || targetIndex < 0 || targetIndex >= chapterSequence.length) return;
        loadChapter(currentStoryDir, chapterSequence[targetIndex]);
    }

    function markChapterJumpInvalid(message) {
        if (chapterJumpInput) chapterJumpInput.classList.add('invalid');
        showChapterJumpHint(message);
    }

    /** 焦点必须离开输入框：否则读者接着按方向键会在输入框里改数字、反复触发跳转 */
    function blurChapterJump() {
        if (chapterJumpInput && typeof chapterJumpInput.blur === 'function') chapterJumpInput.blur();
    }

    /**
     * 按章号跳转：判断标准是「这个章号在目录里存在吗」，不是「小于总章数」——
     * 章节被删过时目录可能是 1、2、5、7，用总章数判断会跳到一个不存在的章。
     */
    function jumpToChapter(raw) {
        const value = String(raw == null ? '' : raw).trim();
        const chapterNo = /^\d+$/.test(value) ? Number(value) : NaN;
        const sameChapter = isOpenChapter(currentStoryDir, chapterNo);
        if (chapterSwitchBlocked(sameChapter)) return false;
        if (!chapterSequence.length) {
            markChapterJumpInvalid('章节目录尚未读取，请先刷新目录');
            return false;
        }
        if (!Number.isSafeInteger(chapterNo) || chapterNo <= 0) {
            markChapterJumpInvalid('请输入有效的章节号（纯数字）');
            return false;
        }
        if (sameChapter) {
            ++storyViewToken;
            clearChapterJumpHint();
            blurChapterJump();
            updateChapterNavigation();
            return true;
        }
        if (chapterSequence.indexOf(chapterNo) < 0) {
            markChapterJumpInvalid('本书共 ' + chapterSequence.length + ' 章（第 '
                    + Math.min.apply(null, chapterSequence) + ' 至 ' + Math.max.apply(null, chapterSequence)
                    + ' 章），没有第 ' + chapterNo + ' 章');
            return false;
        }
        clearChapterJumpHint();
        loadChapter(currentStoryDir, chapterNo);
        blurChapterJump();
        return true;
    }

    btnPrevChapter.addEventListener('click', function () { navigateChapter(-1); });
    btnNextChapter.addEventListener('click', function () { navigateChapter(1); });
    if (btnJumpChapter) btnJumpChapter.addEventListener('click', function () { jumpToChapter(chapterJumpInput.value); });
    if (chapterJumpInput) {
        // 回车即跳转；输入时清掉上一次的描红，不让错误态一直挂着
        chapterJumpInput.addEventListener('keydown', function (event) {
            if (event.key === 'Enter') {
                event.preventDefault();
                jumpToChapter(chapterJumpInput.value);
            } else if (event.key === 'Escape') {
                chapterJumpInput.value = currentChapterNo == null ? '' : String(currentChapterNo);
                clearChapterJumpHint();
                blurChapterJump();
            }
        });
        chapterJumpInput.addEventListener('input', function () {
            chapterJumpInput.classList.remove('invalid');
            clearChapterJumpHint();
        });
        chapterJumpInput.addEventListener('focus', function () {
            // 点进来直接全选，打字即覆盖当前章号
            if (typeof chapterJumpInput.select === 'function') chapterJumpInput.select();
        });
    }

    // 定位卡片按钮：上一处/下一处只在多处命中时可用，重新定位按当前正文重跑一次匹配
    if (btnLocatePrev) btnLocatePrev.addEventListener('click', function () { stepChapterLocate(-1); });
    if (btnLocateNext) btnLocateNext.addEventListener('click', function () { stepChapterLocate(1); });
    if (btnLocateRetry) btnLocateRetry.addEventListener('click', function () {
        if (paintChapterLocate() && chapterLocate.tier === 'MISSING') showToast('当前正文里仍未找到该证据，可能已被修改');
    });
    if (btnLocateEdit) btnLocateEdit.addEventListener('click', function () {
        if (chapterSaving || chapterViewDiv.classList.contains('editing')) return;
        enterChapterEditMode(false);
    });
    if (btnLocateClose) btnLocateClose.addEventListener('click', function () {
        clearChapterLocate();
        renderChapterWithRanges(contentReadonly, contentReadonly.textContent, []);
    });

    // 就地编辑：与阅读态共用同一段正文的样式（class=chapter-text），仅变成 contenteditable
    // 进入编辑时把光标放到末尾，避免首字位置突兀
    function focusAtEnd(el) {
        el.focus();
        try {
            const range = document.createRange();
            range.selectNodeContents(el);
            range.collapse(false);
            const sel = window.getSelection();
            sel.removeAllRanges();
            sel.addRange(range);
        } catch (e) { /* 老浏览器兜底，focus 即可 */ }
    }

    // 粘贴只保留纯文本，避免从外部粘贴时把样式/超链接带进来污染正文
    contentEdit.addEventListener('paste', function (e) {
        e.preventDefault();
        const text = (e.clipboardData || window.clipboardData).getData('text/plain');
        if (document.execCommand) {
            document.execCommand('insertText', false, text);
        } else {
            // 现代浏览器兜底：Range + getSelection 插入文本
            const sel = window.getSelection();
            if (sel && sel.rangeCount) {
                sel.getRangeAt(0).insertNode(document.createTextNode(text));
                sel.collapseToEnd();
            }
        }
    });

    /**
     * 进入编辑态（唯一入口）：btnEdit 与段落级编辑「采用改写」都走这里。
     * 之前段落编辑自己手动切元素可见性、漏了 editing class 与焦点，
     * 导致视觉上不是编辑态、而 maybeShowSegmentToolbar 又按编辑态判断 → 工具条不再出现。
     */
    function enterChapterEditMode(preserveText) {
        contentReadonly.classList.add('hidden');
        contentReadonly.classList.remove('conflict-latest');
        contentEdit.classList.remove('hidden');
        if (!preserveText) {
            contentEdit.textContent = contentReadonly.textContent;
        }
        btnEdit.classList.add('hidden');
        btnSave.classList.remove('hidden');
        btnSaveRebuild.classList.remove('hidden');
        btnCancelEdit.classList.remove('hidden');
        // 编辑态隐藏重建入口：正文还在改动中，此时重建的是落盘版本，容易让人误以为改的是当前内容
        if (btnRebuildMemory) btnRebuildMemory.classList.add('hidden');
        saveResult.classList.add('hidden');
        chapterViewDiv.classList.add('editing');
        focusAtEnd(contentEdit);
        // 记录进入时的内容：返回目录前据此判断有没有未保存改动
        chapterSnapshotOnEnter = contentEdit.innerText || '';
    }

    btnEdit.addEventListener('click', function () {
        enterChapterEditMode(false);
    });

    btnCancelEdit.addEventListener('click', function () {
        chapterViewDiv.classList.remove('editing');
        contentEdit.classList.add('hidden');
        contentReadonly.classList.remove('hidden');
        contentReadonly.classList.remove('conflict-latest');
        btnEdit.classList.remove('hidden');
        btnSave.classList.add('hidden');
        btnSaveRebuild.classList.add('hidden');
        btnCancelEdit.classList.add('hidden');
        if (btnRebuildMemory) btnRebuildMemory.classList.remove('hidden');
        saveResult.classList.add('hidden');
        chapterSnapshotOnEnter = null;
        // 取消编辑即放弃本次草稿：冲突提示与恢复入口一并收掉，避免带到下一次编辑。
        chapterRevisionConflict = false;
        btnReloadChapter.classList.add('hidden');
    });

    // 保存结果提示：必须保留基类 save-result，否则 .save-result.warning/success/error
    // 的颜色与字号规则全部失效（旧实现直接 className 覆盖导致提示样式错乱）
    function showSaveResult(kind, text) {
        saveResult.className = 'save-result ' + kind;
        saveResult.textContent = text;
        saveResult.classList.remove('hidden');
    }

    function reloadChapterAfterConflict() {
        if (!chapterRevisionConflict || chapterSaving || currentChapterNo == null) return;
        var storyDir = currentStoryDir;
        var chapterNo = currentChapterNo;
        var token = ++chapterOperationToken;
        setChapterSaving(true);
        showSaveResult('warning', '正在读取最新正文，草稿会保留在编辑框中…');
        return fetchJson('/api/stories/' + encodeURIComponent(storyDir) + '/chapters/' + chapterNo)
        .then(function (ch) {
            if (token !== chapterOperationToken || storyDir !== currentStoryDir || chapterNo !== currentChapterNo) return;
            if (!ch || ch.chapterNo !== chapterNo || typeof ch.content !== 'string') throw new Error('返回的章节与请求不匹配');
            var draft = contentEdit.classList.contains('hidden') ? contentReadonly.innerText : contentEdit.innerText;
            contentEdit.textContent = draft;
            enterChapterEditMode(true);
            contentReadonly.textContent = ch.content;
            contentReadonly.classList.remove('hidden');
            contentReadonly.classList.add('conflict-latest');
            chapterViewTitle.textContent = '第 ' + ch.chapterNo + ' 章 ' + ch.title;
            currentChapterRevision = ch.revision || null;
            chapterRevisionConflict = false;
            btnReloadChapter.classList.add('hidden');
            clearChapterLocate();
            chapterHasUnsavedEdits = true;
            syncChapterSaveButton();
            showSaveResult('warning', '已读取最新正文展示在上方供对照；本地草稿保留在下方编辑框，请人工合并后再保存。');
        })
        .catch(function (err) {
            if (token !== chapterOperationToken || storyDir !== currentStoryDir || chapterNo !== currentChapterNo) return;
            showSaveResult('error', '读取最新版本失败：' + (err.message || err) + '；本地草稿仍保留，可稍后重试。');
        })
        .finally(function () {
            if (token === chapterOperationToken) setChapterSaving(false);
        });
    }

    // 后端异常 message 为 null 时 warning 会拼出 "回流失败：null" 之类的尾巴，展示前清理
    function normalizeWarning(w) {
        w = (w || '').trim();
        if (!w) return '';
        return w.replace(/:?\s*null\s*$/, '');
    }

    function memoryRebuildConfirmation() {
        var index = chapterSequence.indexOf(currentChapterNo);
        var later = index >= 0 ? chapterSequence.length - index - 1 : 0;
        return window.confirm('将调用模型重建本章记忆，可能需要几分钟。'
                + (later > 0 ? '\n本章之后还有 ' + later + ' 章：其关联记忆会保留为补算待办，'
                    + '下次续写前按顺序重建，可能产生额外模型耗时和费用。' : '')
                + '\n继续？');
    }

    function memoryRebuildResult(resp, chapterNo, prefix) {
        var warning = normalizeWarning(resp.warning);
        var index = chapterSequence.indexOf(chapterNo);
        var later = index >= 0 ? chapterSequence.length - index - 1 : 0;
        var pendingHint = '已保留补算待办，可稍后重试；续写前也会自动补算。';
        if (warning) {
            return { kind: 'warning', text: prefix + '记忆重建未完成：' + warning + '。' + pendingHint,
                toast: '记忆重建未完成，已保留补算待办' };
        }
        if (resp.partial) {
            return { kind: 'warning', text: prefix + '本章摘要为残缺记忆，账本/伏笔需复核。' + pendingHint,
                toast: '本章记忆已重建，但需复核' };
        }
        if (!resp.summaryUpdated) {
            return { kind: 'warning', text: prefix + '本章记忆未确认更新。' + pendingHint,
                toast: '本章记忆未确认更新' };
        }
        return { kind: later > 0 ? 'warning' : 'success',
            text: prefix + '本章记忆已重建。' + (later > 0
                ? '后续 ' + later + ' 章的关联记忆已留待办，将在续写前补算。' : ''),
            toast: later > 0 ? '本章记忆已重建，后续章节待补算' : '本章记忆已重建' };
    }

    btnReloadChapter.addEventListener('click', reloadChapterAfterConflict);

    function saveChapter(rebuild) {
        if (!currentStoryDir || currentChapterNo == null || chapterSaving) return;
        if (chapterRevisionConflict) {
            showSaveResult('warning', '本章已在别处更新。请先点「读取最新版本」，保留草稿核对后再保存。');
            return;
        }
        if (rebuild && !memoryRebuildConfirmation()) return;
        var storyDir = currentStoryDir;
        var chapterNo = currentChapterNo;
        var token = ++chapterOperationToken;
        setChapterSaving(true);
        saveResult.classList.add('hidden');
        saveResult.textContent = '';
        // 阅读态可能已有段落改写；提交什么就在成功后显示什么，不能回读旧编辑框。
        var inEditMode = !contentEdit.classList.contains('hidden');
        var currentText = inEditMode ? contentEdit.innerText : contentReadonly.innerText;
        var body = { content: currentText };
        if (rebuild) body.reflow = true;
        if (currentChapterRevision) body.expectedRevision = currentChapterRevision;
        showSaveResult('warning', rebuild ? '正在保存并重建本章记忆（调用模型，可能需要几分钟）…' : '正在保存…');
        fetch(API_BASE + '/api/stories/' + encodeURIComponent(storyDir) + '/chapters/' + chapterNo, {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        })
        .then(function (r) {
            var ct = (r.headers.get('content-type') || '').toLowerCase();
            if (ct.indexOf('application/json') === -1) {
                if (r.status === 409) throw new Error('章节暂时无法保存，请稍后重试');
                throw new Error('服务暂不可用（' + r.status + '），请稍后重试');
            }
            return r.json().then(function (responseBody) {
                if (!r.ok) {
                    var fallback = r.status === 409 ? '该故事正在运行作业或执行维护，请稍后重试' : '请求失败（' + r.status + '）';
                    var httpError = new Error(responseBody && responseBody.message ? responseBody.message : fallback);
                    httpError.status = r.status;
                    httpError.code = responseBody && responseBody.code;
                    throw httpError;
                }
                return responseBody;
            });
        })
        .then(function (resp) {
            if (token !== chapterOperationToken || storyDir !== currentStoryDir || chapterNo !== currentChapterNo) return;
            chapterRevisionConflict = false;
            btnReloadChapter.classList.add('hidden');
            currentChapterRevision = resp.revision || null;
            setChapterSaving(false);
            var result = rebuild ? memoryRebuildResult(resp, chapterNo, '正文已保存。') : {
                kind: 'success', text: '正文已保存。记忆未同步——如改动涉及情节，请点「重建本章记忆」。',
                toast: '正文已保存'
            };
            chapterViewDiv.classList.remove('editing');
            contentEdit.classList.add('hidden');
            contentReadonly.classList.remove('hidden');
            contentReadonly.classList.remove('conflict-latest');
            contentReadonly.textContent = currentText;
            contentEdit.textContent = currentText;
            // 正文已变：旧高亮区间失效。卡片留着（用户往往还想回头确认改对了没有），状态改成“请重新定位”。
            invalidateChapterLocate();
            btnEdit.classList.remove('hidden');
            btnCancelEdit.classList.add('hidden');
            btnRebuildMemory.classList.remove('hidden');
            chapterSnapshotOnEnter = null;
            chapterHasUnsavedEdits = false;
            syncChapterSaveButton();
            showSaveResult(result.kind, result.text);
            showToast(result.toast);
        })
        .catch(function (err) {
            if (token !== chapterOperationToken || storyDir !== currentStoryDir || chapterNo !== currentChapterNo) return;
            setChapterSaving(false);
            if (err && err.status === 409 && err.code === '0013') {
                chapterRevisionConflict = true;
                btnReloadChapter.classList.remove('hidden');
                var conflictMessage = '此章已在别处修改。请点「读取最新版本」核对；本地草稿会保留，不会覆盖对方修改。';
                showSaveResult('warning', conflictMessage);
                showToast(conflictMessage);
                return;
            }
            var msg = err && err.message ? err.message : String(err);
            if (/failed to fetch|networkerror|load failed|net::err/i.test(msg)) {
                msg = '无法连接后端服务，请确认应用已启动；正文本次可能未保存，请刷新确认后重试';
            }
            showSaveResult('error', '保存失败：' + msg);
            showToast('保存失败：' + msg);
        });
    }

    btnSave.addEventListener('click', function () { saveChapter(false); });
    btnSaveRebuild.addEventListener('click', function () { saveChapter(true); });

    /**
     * 重建本章记忆：保存默认只落盘，这是让摘要/账本/向量索引跟上正文的显式入口。
     * 与保存共用后端同一把作业互斥，冲突时后端返回 409。
     */
    btnRebuildMemory.addEventListener('click', function () {
        if (!currentStoryDir || currentChapterNo == null || chapterSaving) return;
        // 重建读的是落盘正文：有未保存改动时先保存，否则会把旧正文的摘要写回记忆
        if (chapterHasUnsavedEdits || chapterViewDiv.classList.contains('editing')) {
            showSaveResult('warning', '有未保存的改动，请先点「保 存」再重建记忆');
            return;
        }
        if (!memoryRebuildConfirmation()) return;
        var storyDir = currentStoryDir;
        var chapterNo = currentChapterNo;
        var token = ++chapterOperationToken;
        setChapterSaving(true);
        showSaveResult('warning', '正在重建本章记忆（调用模型，可能需要几分钟，请勿关闭窗口）…');
        fetch(API_BASE + '/api/stories/' + encodeURIComponent(storyDir)
                + '/chapters/' + chapterNo + '/rebuild-memory', { method: 'POST' })
        .then(function (r) {
            if (r.status === 409) throw new Error('该故事有运行中的作业，请等待完成后再重建');
            var ct = (r.headers.get('content-type') || '').toLowerCase();
            if (ct.indexOf('application/json') === -1) {
                throw new Error('服务暂不可用（' + r.status + '），请稍后重试');
            }
            return r.json().then(function (body) {
                if (!r.ok) throw new Error((body && body.message) ? body.message : '请求失败（' + r.status + '）');
                return body;
            });
        })
        .then(function (resp) {
            if (token !== chapterOperationToken || storyDir !== currentStoryDir || chapterNo !== currentChapterNo) return;
            setChapterSaving(false);
            var result = memoryRebuildResult(resp, chapterNo, '');
            showSaveResult(result.kind, result.text);
            showToast(result.toast);
        })
        .catch(function (err) {
            if (token !== chapterOperationToken || storyDir !== currentStoryDir || chapterNo !== currentChapterNo) return;
            setChapterSaving(false);
            var msg = err && err.message ? err.message : String(err);
            if (/failed to fetch|networkerror|load failed|net::err/i.test(msg)) {
                msg = '无法连接后端服务，请确认应用已启动；请刷新确认状态后重试';
            }
            showSaveResult('error', '记忆重建请求失败：' + msg + '；补算待办会由后端保留。');
            showToast('记忆重建请求失败');
        });
    });

    function loadStories() {
        storiesDiv.innerHTML = '<p class="empty-hint">加载中...</p>';
        fetchJson('/api/stories')
        .then(function (stories) {
            if (stories.length === 0) {
                storiesDiv.innerHTML = '<p class="empty-hint">暂无故事，去创建一个吧</p>';
                return;
            }
            storiesDiv.innerHTML = stories.map(function (s) {
                const date = new Date(s.lastModifiedMs).toLocaleString('zh-CN');
                const badge = s.activeJob ? '<span class="active-badge">生成中</span>' : '';
                // 还没有章节时禁用导出：后端会 404，前端提前拦掉更直观
                const exportDisabled = s.chapterCount > 0 ? '' : ' disabled title="还没有章节可导出"';
                return '<div class="story-card" data-dir="' + esc(s.storyDirName) + '">'
                    + '<div><div class="story-title">' + esc(s.novelTitle) + '</div>'
                    + '<div class="story-meta">' + s.chapterCount + ' 章 · ' + date + '</div>'
                    + '<div class="story-actions">'
                    + '<button type="button" class="btn-export" data-format="txt"' + exportDisabled + ' title="每章一个文件打包下载，解压即文件夹">导出TXT</button>'
                    + '<button type="button" class="btn-export" data-format="md"' + exportDisabled + ' title="每章一个 Markdown 文件打包下载，解压即文件夹">导出MD</button>'
                    + '<button type="button" class="btn-export" data-format="docx"' + exportDisabled + ' title="每章一个 Word 文件打包下载，解压即文件夹">导出Word</button>'
                    + '<button type="button" class="btn-export btn-danger" data-delete="1" data-title="' + esc(s.novelTitle)
                    + '" title="删除这本小说（正文、记忆、向量索引一并删除，不可恢复）">删除</button>'
                    + '</div></div>'
                    + badge + '</div>';
            }).join('');
            storiesDiv.querySelectorAll('.story-card').forEach(function (card) {
                card.addEventListener('click', function () {
                    loadChapters(card.dataset.dir);
                });
            });
            // 导出按钮在整卡可点的卡片内部：stopPropagation 防止误触发进章节列表
            storiesDiv.querySelectorAll('.btn-export').forEach(function (btn) {
                btn.addEventListener('click', function (e) {
                    e.stopPropagation();
                    if (btn.dataset.delete) {
                        deleteStory(btn.closest('.story-card').dataset.dir, btn.dataset.title, btn);
                        return;
                    }
                    downloadBookExport(btn.closest('.story-card').dataset.dir, btn.dataset.format, btn);
                });
            });
        })
        .catch(function (err) {
            storiesDiv.innerHTML = '<p class="empty-hint">加载失败：' + esc(err.message) + '</p>';
        });
    }

    // 删除故事：二次确认（不可恢复）→ 后端删目录 + 清该故事的记忆向量集合 → 刷新列表。
    // 若当前正打开这本的章节视图，删完回到故事库（否则会停在一个已不存在的故事上）
    function deleteStory(dir, title, btn) {
        var name = title || dir;
        if (!confirm('确认删除《' + name + '》？\n\n'
                + '将删除这本小说的全部正文、章节记忆、蓝图账本与向量索引——'
                + '操作不可恢复，无法撤销。\n\n'
                + '如需留档，请先点「导出TXT/MD/Word」备份。')) {
            return;
        }
        if (btn) { btn.disabled = true; }
        fetchJson('/api/stories/' + encodeURIComponent(dir) + '/delete', { method: 'POST' })
        .then(function () {
            showToast('已删除：' + name);
            // 当前浏览的正是被删的故事：退回故事库，避免章节区停留在已删数据上
            if (currentStoryDir === dir) {
                closeBook();
            }
            loadStories();
        })
        .catch(function (err) {
            showToast('删除失败：' + err.message);
            if (btn) { btn.disabled = false; }
        });
    }

    // ===== 整本导出：不能走 fetchJson（它强制要求 JSON 响应），用原生 fetch + blob 触发下载 =====
    function downloadBookExport(storyDir, format, btn) {
        const url = API_BASE + '/api/stories/' + encodeURIComponent(storyDir) + '/export?format=' + encodeURIComponent(format);
        const original = btn.textContent;
        btn.disabled = true;
        btn.textContent = '导出中…';
        fetch(url).then(function (r) {
            if (!r.ok) {
                return r.json().catch(function () { return {}; }).then(function (body) {
                    throw new Error(body.message || body.error || ('导出失败（' + r.status + '）'));
                });
            }
            // 文件名取 RFC 5987 的 filename*（后端 ContentDisposition 以 UTF-8 输出，中文不乱码）
            const cd = r.headers.get('content-disposition') || '';
            const m = /filename\*\s*=\s*UTF-8''([^;]+)/i.exec(cd);
            const name = m ? decodeURIComponent(m[1]) : ('novel-export.' + format);
            return r.blob().then(function (blob) { return { blob: blob, name: name }; });
        }).then(function (pack) {
            const a = document.createElement('a');
            const objUrl = URL.createObjectURL(pack.blob);
            a.href = objUrl;
            a.download = pack.name;
            document.body.appendChild(a);
            a.click();
            a.remove();
            setTimeout(function () { URL.revokeObjectURL(objUrl); }, 1000);
        }).catch(function (err) {
            alert('导出失败：' + err.message);
        }).finally(function () {
            btn.disabled = false;
            btn.textContent = original;
        });
    }

    function loadChapters(storyDir, resetWorkspace = false) {
        if (chapterSwitchBlocked()) return;
        const token = ++storyViewToken;
        clearBookTransientUi();
        updateChapterNavigation();
        function showChapterList(chapters, restoreError) {
            if (token !== storyViewToken) return;   // 过期响应：用户已切到别的故事
            if (chapterSwitchBlocked()) return;
            // 与“当前显示”绑定：保存/相邻章导航都读 currentStoryDir，不能只在 click 时赋值
            const changedBook = currentStoryDir !== storyDir;
            currentStoryDir = storyDir;
            currentChapterNo = null;
            currentChapterRevision = null;
            chapterSequence = chapters.map(function (chapter) { return chapter.chapterNo; });
            clearChapterLocate();
            libraryList.classList.add('hidden');
            chapterViewDiv.classList.add('hidden');
            chapterListDiv.classList.remove('hidden');
            hideChapterNav();
            if (bookWorkspace && (changedBook || resetWorkspace)) bookWorkspace.open(storyDir);
            syncBookNavigation();
            chapterListTitle.textContent = '章节目录';
            if (restoreError) {
                chaptersDiv.innerHTML = '<p class="empty-hint">' + esc(restoreError.message) + '</p>';
                if (bookWorkspace) bookWorkspace.selectTab('runs');
                cpStatus('回滚尚未完成，请在原检查点点击「继续回滚」。', 'error');
                loadCheckpoints(storyDir);
                return;
            }
            if (chapters.length === 0) {
                chaptersDiv.innerHTML = '<p class="empty-hint">暂无章节</p>';
                // 不能直接 return：否则上一个故事的概览/账本/检查点留在页面上，
                // 点“回滚”会回滚到旧故事（按钮闭包仍指向旧 storyDir）。这里也要刷新一次
                loadWorkbench(storyDir);
                loadCheckpoints(storyDir);
                return;
            }
            chaptersDiv.innerHTML = chapters.map(function (c) {
                return '<div class="chapter-card" data-no="' + c.chapterNo + '">'
                    + '<span>第 ' + c.chapterNo + ' 章 ' + esc(c.title) + '</span>'
                    + '<span class="story-meta">' + c.contentLength + ' 字</span></div>';
            }).join('');
            chaptersDiv.querySelectorAll('.chapter-card').forEach(function (card) {
                card.addEventListener('click', function () {
                    loadChapter(storyDir, parseInt(card.dataset.no, 10));
                });
            });
            loadWorkbench(storyDir);
            loadCheckpoints(storyDir);
        }
        fetchJson('/api/stories/' + encodeURIComponent(storyDir) + '/chapters')
        .then(function (chapters) { showChapterList(chapters); })
        .catch(function (err) {
            if (token !== storyViewToken) return;
            if (err.code === '0015') showChapterList([], err);
            else showToast('加载章节失败：' + err.message);
        });
    }

    function loadWorkbench(storyDir) {
        workbenchMetrics.innerHTML = '<p class="empty-hint">概览加载中...</p>';
        fetchJson('/api/stories/' + encodeURIComponent(storyDir) + '/workbench')
        .then(function (data) {
            if (storyDir !== currentStoryDir) return;
            document.getElementById('book-workspace-title').textContent = data.novelTitle || '书内工作区';
            workbenchTitle.textContent = '故事概要';
            storyOverviewIntro.textContent = data.storyOverview || '暂无故事简介';
            renderStoryPlan(data);
            var m = data.metrics || {};
            workbenchMetrics.innerHTML = [
                metric('章节', data.chapterCount),
                metric('总字数', m.totalWords || 0),
                metric('平均章字数', m.averageChapterWords || 0),
                metric('待确认事实', m.pendingFactCount || 0),
                metric('未回收伏笔', m.unresolvedForeshadowCount || 0),
                metric('未解决质量债', m.unresolvedQualityDebtCount || 0),
                metric('一致性冲突', m.continuityConflictCount || 0)
            ].join('');
            var risks = (data.foreshadowing || []).map(function (f) { return '第' + f.chapterNo + '章 · ' + f.content; })
                .concat((data.pendingFacts || []).map(function (f) { return '待确认 · ' + f.name + '：' + f.status; }))
                .concat((data.qualityDebts || []).filter(function (d) { return !d.resolved; }).map(function (d) { return '质量债 · 第' + d.chapterNo + '章'; }));
            document.getElementById('workbench-risks').innerHTML = risks.length ? risks.slice(0, 12).map(function (x) { return '<div class="compact-row">' + esc(x) + '</div>'; }).join('') : '<p class="empty-hint">暂无待处理项</p>';
            // 工作区的人物/物品/势力/伏笔面板复用同一份工作台数据，避免两套口径
            if (bookWorkspace) { bookWorkspace.updateWorkbench(data); }
        })
        .catch(function (err) {
            if (storyDir === currentStoryDir) {
                workbenchMetrics.innerHTML = '<p class="empty-hint">加载失败：' + esc(err.message) + '</p>';
            }
        });
    }

    // ===== 检查点与回滚 =====
    const checkpointListDiv = document.getElementById('checkpoint-list');
    const checkpointStatus = document.getElementById('checkpoint-status');
    const btnNewCheckpoint = document.getElementById('btn-new-checkpoint');
    const btnRefreshCheckpoints = document.getElementById('btn-refresh-checkpoints');

    function cpStatus(msg, type) {
        checkpointStatus.textContent = msg;
        checkpointStatus.classList.remove('hidden');
        checkpointStatus.classList.toggle('has-config', type === 'ok' || type === 'error');
        checkpointStatus.style.borderColor = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
        checkpointStatus.style.color = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
    }

    function formatCpTime(ms) {
        if (!ms) return '';
        var d = new Date(ms);
        function pad(n) { return n < 10 ? '0' + n : '' + n; }
        return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
            + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
    }

    function loadCheckpoints(storyDir) {
        checkpointListDiv.innerHTML = '<p class="empty-hint">加载中...</p>';
        fetchJson('/api/stories/' + encodeURIComponent(storyDir) + '/checkpoints')
        .then(function (list) {
            if (storyDir !== currentStoryDir) return;
            if (!list || list.length === 0) {
                checkpointListDiv.innerHTML = '<p class="empty-hint">暂无检查点，进程自动打点后或手动快照后出现</p>';
                return;
            }
            checkpointListDiv.innerHTML = list.map(function (cp) {
                var typeTag = cp.type === 'MANUAL' ? '<span class="cp-version" style="color:var(--gold);border-color:var(--gold)">MANUAL</span>'
                    : '<span class="cp-version">AUTO</span>';
                var currentTag = cp.current ? '<span class="cp-current">● 当前</span>' : '';
                var btn = cp.current && !cp.restorePending ? '' : '<button class="btn-secondary" data-restore="'
                    + esc(cp.checkpointId) + '">' + (cp.restorePending ? '继续回滚' : '回 滚') + '</button>';
                return '<div class="cp-item">'
                    + '<div class="cp-item-head">'
                    + '<span class="cp-version">v' + cp.versionNo + '</span>'
                    + typeTag + currentTag
                    + '<span class="cp-name">' + esc(cp.name || '（未命名）') + '</span>'
                    + '</div>'
                    + '<div class="cp-item-meta">' + cp.chapterCount + ' 章 · ' + cp.fileCount + ' 文件 · ' + formatCpTime(cp.createdAtMs) + '</div>'
                    + (btn ? '<div>' + btn + '</div>' : '')
                    + '</div>';
            }).join('');
            checkpointListDiv.querySelectorAll('[data-restore]').forEach(function (btn) {
                btn.addEventListener('click', function () { restoreCheckpoint(storyDir, btn.dataset.restore); });
            });
        })
        .catch(function (err) {
            checkpointListDiv.innerHTML = '<p class="empty-hint">加载失败：' + esc(err.message) + '</p>';
        });
    }

    function restoreCheckpoint(storyDir, checkpointId) {
        if (chapterSwitchBlocked()) return;
        var item = document.querySelector('[data-restore="' + checkpointId + '"]');
        if (!confirm('确认回滚到该检查点？\n\n此操作将把章节、蓝图、账本恢复到该点，并裁剪之后的全部章节（破坏性操作，无法撤销）。建议先打一个当前快照。')) return;
        if (item) item.disabled = true;
        fetchJson('/api/stories/' + encodeURIComponent(storyDir) + '/checkpoints/' + encodeURIComponent(checkpointId) + '/restore', { method: 'POST' })
        .then(function () {
            cpStatus('回滚完成，已刷新概览', 'ok');
            if (storyDir === currentStoryDir) loadChapters(storyDir, true);
        })
        .catch(function (err) {
            cpStatus('回滚失败：' + err.message, 'error');
            if (item) item.disabled = false;
        });
    }

    btnRefreshCheckpoints.addEventListener('click', function () {
        if (currentStoryDir) {
            cpStatus('', undefined);
            checkpointStatus.classList.add('hidden');
            loadCheckpoints(currentStoryDir);
        }
    });

    btnNewCheckpoint.addEventListener('click', function () {
        if (!currentStoryDir) return;
        var name = prompt('给这个快照起个名字（必填）：', '');
        if (name === null) return;
        name = name.trim();
        if (!name) { cpStatus('快照名称不能为空', 'error'); return; }
        fetchJson('/api/stories/' + encodeURIComponent(currentStoryDir) + '/checkpoints', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ name: name })
        })
        .then(function () {
            cpStatus('快照已创建', 'ok');
            loadCheckpoints(currentStoryDir);
        })
        .catch(function (err) { cpStatus('创建快照失败：' + err.message, 'error'); });
    });

    function renderStoryPlan(data) {
        var el = document.getElementById('story-plan');
        if (!el) return;
        if (data.planningMode === 'MINI_ARC') {
            renderMiniArcPlan(el, data);
            return;
        }
        var current = data.latestChapterNo || data.chapterCount || 0;
        var total = data.estimatedTotalChapters;
        var min = data.estimatedRemainingChaptersMin;
        var max = data.estimatedRemainingChaptersMax;
        var phase = data.storyPhase || 'NORMAL';
        var phaseNames = { NORMAL: '常规推进', PREPARATION: '终局准备', ESCALATION: '冲突升级', WAR: '决战阶段', RESOLUTION: '收束阶段', EPILOGUE: '尾声' };
        var estimate = total ? ('预计总章数约 ' + total + ' 章') : '预计总章数尚未形成';
        // 以预计总章数减当前实际章节数为准，避免滚动蓝图中旧的剩余章数滞后。
        var remaining = '剩余章数待下一版蓝图校准';
        if (total != null && current != null) {
            remaining = '预计还剩 ' + Math.max(0, Number(total) - Number(current)) + ' 章';
        } else if (min != null && max != null) {
            remaining = min === max ? ('预计还剩 ' + min + ' 章') : ('预计还剩 ' + min + '～' + max + ' 章');
        }
        var html = '<div class="story-plan-head"><b>篇幅与完结进度</b><span class="story-phase">' + esc(phaseNames[phase] || phase) + '</span></div>'
            + '<div class="story-plan-line">' + esc(estimate) + ' · 当前第 ' + esc(String(current)) + ' 章 · ' + esc(remaining) + '</div>';
        var done = data.completedFinaleBeats || [];
        var todo = data.remainingFinaleBeats || [];
        if (data.finalVolumeDeclared || done.length || todo.length) {
            html += '<div class="finale-label">' + (data.finalVolumeDeclared ? '收官卷已声明' : '终局节点') + '</div>';
            html += '<div class="finale-beats">';
            done.forEach(function (beat) { html += '<span class="beat done">已完成 · ' + esc(beat) + '</span>'; });
            todo.forEach(function (beat) { html += '<span class="beat">待完成 · ' + esc(beat) + '</span>'; });
            html += '</div>';
        }
        el.innerHTML = html;
    }

    function renderMiniArcPlan(el, data) {
        var arc = data.miniArc;
        var current = data.latestChapterNo || data.chapterCount || 0;
        var html = '<div class="story-plan-head"><b>当前小幕</b><span class="story-phase">小幕推进</span></div>';
        if (!arc) {
            html += '<div class="story-plan-line">尚无当前小幕 · 当前第 ' + esc(String(current)) + ' 章</div>';
            el.innerHTML = html;
            return;
        }
        if (arc.reviewBased) {
            html += '<div class="story-plan-line">最近实写：第 ' + esc(String(arc.startChapter || '?')) + '–'
                + esc(String(arc.endChapter || arc.startChapter || '?')) + ' 章</div>';
            if (arc.brief) html += '<div class="story-plan-line"><b>本幕回顾：</b>' + esc(arc.brief) + '</div>';
            if (arc.timePoint) html += '<div class="story-plan-line"><b>落点时间：</b>' + esc(arc.timePoint) + '</div>';
            (arc.progress || []).forEach(function (p) {
                if (p) html += '<div class="story-plan-line">· ' + esc(p.outcome || '')
                    + (p.chapterNo ? '（第' + esc(String(p.chapterNo)) + '章）' : '') + '</div>';
            });
            var reviewFacts = arc.facts || [];
            if (reviewFacts.length) {
                html += '<div class="finale-label">当前有效设定</div><div class="finale-beats">';
                reviewFacts.forEach(function (fact) {
                    html += '<span class="beat">' + esc(fact.key) + '：' + esc(fact.value || '') + '</span>';
                });
                html += '</div>';
            }
            el.innerHTML = html;
            return;
        }
        html += '<div class="story-plan-line">第 ' + esc(String(arc.startChapter || '?')) + ' 章起'
            + (arc.estimatedSpan ? ' · 参考跨度 ' + esc(String(arc.estimatedSpan)) + ' 章' : '')
            + (arc.outcome ? ' · 已写出结果（第 ' + esc(String(arc.outcomeChapter || '?')) + ' 章）' : '')
            + '</div>';
        if (arc.goal) {
            html += '<div class="story-plan-line"><b>目标：</b>' + esc(arc.goal) + '</div>';
        }
        if (arc.resultCriteria) {
            html += '<div class="story-plan-line"><b>结束信号：</b>' + esc(arc.resultCriteria) + '</div>';
        }
        if (arc.outcome) {
            html += '<div class="story-plan-line"><b>实际结果：</b>' + esc(arc.outcome) + '</div>';
        }
        var facts = arc.facts || [];
        if (facts.length) {
            html += '<div class="finale-label">动态设定</div><div class="finale-beats">';
            facts.forEach(function (fact) {
                html += '<span class="beat">' + esc(fact.key) + '：' + esc(fact.value || '') + '</span>';
            });
            html += '</div>';
        }
        el.innerHTML = html;
    }

    function metric(label, value, hint) {
        return '<div class="metric-card"><strong>' + esc(String(value)) + '</strong><span>' + esc(label)
            + (hint ? ' · ' + esc(String(hint)) : '') + '</span></div>';
    }
    // ===== 来源定位：从创作管理追到正文的那一句证据 =====
    // 纯前端字符串比对，不调模型、不落盘。匹配分三档从严到松，每一档都必须如实报给用户：
    // 找不到就明说找不到，绝不随便标一段冒充定位成功。
    const LOCATE_TIERS = {
        EXACT: {label: '已精确定位', level: 'ok'},
        NORMALIZED: {label: '按格式归一化定位', level: 'warn'},
        SEGMENTED: {label: '按省略号分段定位，范围可能略宽', level: 'warn'},
        STALE: {label: '正文已修改，请重新定位', level: 'warn'},
        MISSING: {label: '未能在本章定位，正文可能已被修改', level: 'error'}
    };
    /** 归一化后的索引和原文索引都使用 indexOf / slice 的 UTF-16 偏移。 */
    function normalizeWithMap(source) {
        let text = '', map = [];
        for (let i = 0; i < source.length; i++) {
            const ch = source[i];
            if (/\s/.test(ch)) continue;                 // 空白不参与比对
            let out = ch;
            if (ch === '\u201c' || ch === '\u201d' || ch === '\u2018' || ch === '\u2019' || ch === '"' || ch === '\'') out = '"';
            else if (ch === '\u3002') out = '.';
            else if (ch === '\u3001') out = ',';
            else if (ch === '\uff1a') out = ':';
            else if (ch === '\uff1b') out = ';';
            else if (ch === '\uff01') out = '!';
            else if (ch === '\uff1f') out = '?';
            else if (ch === '\uff0c') out = ',';
            text += out; map.push(i);
        }
        return {text, map};
    }
    /** 省略号与破折号统一成单个分隔符，供分段定位切段 */
    function splitEvidenceSegments(evidence) {
        return String(evidence || '')
            .split(/(?:\.{2,}|\u2026+|\u2014{2,}|-{3,}|\u00b7{2,})/)
            .map(segment => segment.trim())
            .filter(Boolean);
    }

    function locateSegmentedEvidence(haystack, segments) {
        // 从末段向前找。固定某段的起点时，最靠前的合法后续命中也会最早结束。
        let suffixes = null;
        for (let i = segments.length - 1; i >= 0; i--) {
            const needle = normalizeWithMap(segments[i]).text;
            if (!needle) return null;
            const matches = [];
            let next = 0;
            for (let start = haystack.text.indexOf(needle); start >= 0; start = haystack.text.indexOf(needle, start + 1)) {
                const end = start + needle.length;
                if (suffixes) {
                    while (next < suffixes.length && suffixes[next].start < end) next++;
                    if (next === suffixes.length) break;
                }
                matches.push({start, end: suffixes ? suffixes[next].end : end});
            }
            if (!matches.length) return null;
            suffixes = matches;
        }
        let best = null;
        for (const match of suffixes) {
            const start = haystack.map[match.start], end = haystack.map[match.end - 1] + 1;
            if (!best || end - start < best.end - best.start) best = {start, end};
        }
        return best;
    }
    /**
     * 分层定位：返回 {tier, ranges:[{start,end}]}，ranges 是原文区间（左闭右开）。
     * 只在原文上算区间，保证任何一档的结果都能直接用于渲染。
     */
    function locateEvidence(content, evidence) {
        const source = String(content || ''), quote = String(evidence || '').trim();
        if (!source || !quote) return {tier: 'MISSING', ranges: []};
        // 第一档：一字不差
        const exact = [];
        for (let at = source.indexOf(quote); at >= 0; at = source.indexOf(quote, at + quote.length)) {
            exact.push({start: at, end: at + quote.length});
        }
        if (exact.length) return {tier: 'EXACT', ranges: exact};
        // 第二档：去空白 + 统一引号/标点后再找，用映射回原文区间
        const haystack = normalizeWithMap(source), needle = normalizeWithMap(quote).text;
        if (needle.length >= 2 && haystack.text.includes(needle)) {
            const normalized = [];
            for (let at = haystack.text.indexOf(needle); at >= 0; at = haystack.text.indexOf(needle, at + needle.length)) {
                normalized.push({start: haystack.map[at], end: haystack.map[at + needle.length - 1] + 1});
            }
            if (normalized.length) return {tier: 'NORMALIZED', ranges: normalized};
        }
        // 第三档：所有片段都须按证据顺序命中，且各自占一段正文。
        const segments = splitEvidenceSegments(quote);
        if (segments.length >= 2) {
            const match = locateSegmentedEvidence(haystack, segments);
            if (match) return {tier: 'SEGMENTED', ranges: [match]};
        }
        return {tier: 'MISSING', ranges: []};
    }
    /**
     * 把正文渲染成「纯文本 + 若干 mark」。
     *
     * 硬性不变量：渲染后 el.textContent 必须与原文逐字相同——保存读的就是它，
     * 差一个换行都会把用户只是"看了一眼"的正文悄悄改坏。
     * 所以全程用 Text 节点拼接，绝不用 innerHTML 拼正文（正文是模型生成的，也有注入风险）。
     */
    function renderChapterWithRanges(el, content, ranges) {
        el.replaceChildren();
        const source = String(content || '');
        const sorted = (ranges || []).filter(range => Number.isInteger(range.start) && Number.isInteger(range.end)
                && range.start >= 0 && range.end <= source.length
                && range.end > range.start).sort((a, b) => a.start - b.start);
        let cursor = 0;
        sorted.forEach(range => {
            if (range.start < cursor) return;   // 重叠区间只保留先到的，避免切出重复文字
            if (range.start > cursor) el.appendChild(document.createTextNode(source.slice(cursor, range.start)));
            const mark = document.createElement('mark');
            mark.textContent = source.slice(range.start, range.end);
            el.appendChild(mark);
            cursor = range.end;
        });
        if (cursor < source.length) el.appendChild(document.createTextNode(source.slice(cursor)));
    }
    /** 当前这次定位：null 表示没有定位上下文 */
    let chapterLocate = null;

    function clearChapterLocate() {
        chapterLocate = null;
        if (chapterIssueContext) chapterIssueContext.classList.add('hidden');
        if (chapterIssueEvidence) chapterIssueEvidence.textContent = '';
        if (chapterIssueDescription) chapterIssueDescription.textContent = '';
        [btnLocatePrev, btnLocateNext, btnLocateRetry].forEach(btn => { if (btn) btn.disabled = true; });
    }
    /** 正文变更后使旧高亮区间失效，保留卡片供用户重新定位核对。 */
    function invalidateChapterLocate() {
        if (!chapterLocate || !isOpenChapter(chapterLocate.storyDir, chapterLocate.chapterNo)) return;
        chapterLocate.tier = 'STALE';
        chapterLocate.ranges = [];
        chapterLocate.active = -1;
        renderChapterLocateCard();
    }
    function paintChapterLocate() {
        if (!chapterLocate || !isOpenChapter(chapterLocate.storyDir, chapterLocate.chapterNo)) return false;
        const content = contentReadonly.textContent;
        const {tier, ranges} = locateEvidence(content, chapterLocate.evidence);
        chapterLocate.tier = tier;
        chapterLocate.ranges = ranges;
        chapterLocate.active = ranges.length ? 0 : -1;
        renderChapterWithRanges(contentReadonly, content, ranges);
        renderChapterLocateCard();
        focusChapterLocate();
        return true;
    }
    function focusChapterLocate() {
        if (!chapterLocate || chapterLocate.active < 0
                || !isBookChapterVisible() || contentReadonly.classList.contains('hidden')) return;
        const marks = contentReadonly.querySelectorAll('mark');
        const mark = marks[chapterLocate.active];
        if (mark && typeof mark.scrollIntoView === 'function') mark.scrollIntoView({behavior: 'auto', block: 'center'});
    }
    function renderChapterLocateCard() {
        if (!chapterLocate) { clearChapterLocate(); return; }
        const tier = LOCATE_TIERS[chapterLocate.tier] || LOCATE_TIERS.MISSING;
        const total = chapterLocate.ranges.length;
        const position = total ? '第 ' + (chapterLocate.active + 1) + '/' + total + ' 处' : '';
        chapterIssueTitle.textContent = chapterLocate.title || '来源定位';
        chapterIssueDescription.textContent = chapterLocate.description || '';
        chapterIssueEvidence.textContent = chapterLocate.evidence || '未提供证据原文';
        chapterIssueState.textContent = tier.label + (position ? ' · ' + position : '');
        chapterIssueState.className = 'chapter-issue-state is-' + tier.level;
        btnLocatePrev.disabled = total < 2 || chapterLocate.active <= 0;
        btnLocateNext.disabled = total < 2 || chapterLocate.active >= total - 1;
        btnLocateRetry.disabled = false;
        chapterIssueContext.classList.remove('hidden');
    }
    function stepChapterLocate(direction) {
        if (!chapterLocate || chapterLocate.ranges.length < 2) return;
        const next = chapterLocate.active + direction;
        if (next < 0 || next >= chapterLocate.ranges.length) return;
        chapterLocate.active = next;
        renderChapterLocateCard();
        focusChapterLocate();
    }
    /**
     * 从创作管理跳过来的入口（book-workspace 的 openChapter 回调）。
     * 闸门与切章一致：保存中或编辑态都不切走，避免把用户未保存的改动冲掉。
     */
    function openChapterAtEvidence(chapterNo, context) {
        const info = context && typeof context === 'object' ? context : {};
        const storyDir = currentStoryDir;
        if (!storyDir || !Number.isSafeInteger(chapterNo) || chapterNo <= 0) return false;
        const sameChapter = isOpenChapter(storyDir, chapterNo);
        if (chapterSwitchBlocked(sameChapter)) return false;
        if (!chapterSequence.includes(chapterNo)) {
            showToast('第 ' + chapterNo + ' 章不在当前目录里，请先刷新章节目录');
            return false;
        }
        const locate = {
            storyDir,
            chapterNo,
            evidence: typeof info.evidence === 'string' ? info.evidence : '',
            description: typeof info.description === 'string' ? info.description : '',
            title: info.issueId ? '质量问题定位' : '来源定位',
            tier: 'MISSING',
            ranges: [],
            active: -1
        };
        // 书内工作区正忙（保存/预览/处置请求中）时 selectTab 会被拒绝，此时不能继续切章
        if (bookWorkspace && bookWorkspace.selectTab('chapters') === false) {
            showToast('创作管理正在保存或核对，请等待完成后再定位正文');
            return false;
        }
        // 已经在同一章：不必再请求，直接重画高亮
        if (sameChapter) {
            // 同章定位也是一次新的导航意图，早先的跨章请求不得覆盖它。
            ++storyViewToken;
            chapterLocate = locate;
            paintChapterLocate();
            return true;
        }
        loadChapter(storyDir, chapterNo, {locate});
        return true;
    }

    /**
     * 打开章节。options.locate 非空时按来源证据高亮（从创作管理跳过来的路径）。
     * 返回 Promise，只有当前请求的新正文成功渲染后才为 true。
     */
    function loadChapter(storyDir, chapterNo, options) {
        if (chapterSwitchBlocked()) return Promise.resolve(false);
        const locate = options && options.locate ? options.locate : null;
        const token = ++storyViewToken;
        // 换章即作废旧选区与异步段落响应，不把上章弹层带入新章。
        clearBookTransientUi();
        updateChapterNavigation();
        return fetchJson('/api/stories/' + encodeURIComponent(storyDir) + '/chapters/' + chapterNo)
        .then(function (ch) {
            if (token !== storyViewToken) return false;   // 过期响应：已切到别的故事/章节
            if (chapterSwitchBlocked()) return false;   // 等待期间也可能开始修改旧章
            if (!ch || ch.chapterNo !== chapterNo || typeof ch.content !== 'string') {
                throw new Error('返回的章节与请求不匹配');
            }
            ++chapterOperationToken;
            clearBookTransientUi();
            clearChapterLocate();
            // 打开的章属于哪个故事，currentStoryDir 就必须是哪个——保存读写都以它为准
            currentStoryDir = storyDir;
            chapterViewDiv.classList.remove('editing');
            chapterListDiv.classList.add('hidden');
            chapterViewDiv.classList.remove('hidden');
            chapterViewTitle.textContent = '第 ' + ch.chapterNo + ' 章 ' + ch.title;
            contentReadonly.textContent = ch.content;
            currentChapterNo = ch.chapterNo;
            currentChapterRevision = ch.revision || null;
            chapterRevisionConflict = false;
            btnReloadChapter.classList.add('hidden');
            btnEdit.classList.remove('hidden');
            btnSave.classList.add('hidden');
            btnSaveRebuild.classList.add('hidden');
            btnCancelEdit.classList.add('hidden');
            if (btnRebuildMemory) btnRebuildMemory.classList.remove('hidden');
            contentEdit.classList.add('hidden');
            contentReadonly.classList.remove('hidden');
            contentReadonly.classList.remove('conflict-latest');
            saveResult.classList.add('hidden');
            // 换章：清掉上一章的段落级改动状态（未保存的改动只对原章有效）
            chapterHasUnsavedEdits = false;
            chapterSnapshotOnEnter = null;
            syncBookNavigation();
            if (locate && locate.storyDir === storyDir && locate.chapterNo === chapterNo) {
                chapterLocate = locate;
                paintChapterLocate();
            }
            // 全局页已切走时不滚动隐藏正文；重新进入小说库再由导航显示。
            if (isBookChapterVisible() && !locate) chapterViewTitle.scrollIntoView({ behavior: 'auto', block: 'start' });
            return true;
        })
        .catch(function (err) {
            if (token === storyViewToken) showToast('加载章节失败：' + err.message);
            return false;
        });
    }


    // ===== 段落级编辑：选中文本 → 润色/扩写/续写 =====
    // 只在阅读态生效（编辑态下用户已经在直接改字，浮动条会挡住输入）。
    // 结果不直接落盘：先做左右对照，用户点「采用改写」才替换到编辑框并走既有保存链路。
    const segmentToolbar = document.getElementById('segment-toolbar');
    const segmentDialog = document.getElementById('segment-dialog');
    const segmentDialogTitle = document.getElementById('segment-dialog-title');
    const segmentOriginal = document.getElementById('segment-original');
    const segmentEdited = document.getElementById('segment-edited');
    const segmentNote = document.getElementById('segment-note');
    const btnSegmentClose = document.getElementById('btn-segment-close');
    const btnSegmentApply = document.getElementById('btn-segment-apply');
    const btnSegmentDiscard = document.getElementById('btn-segment-discard');

    /** 本次选中的片段与上下文：工具条点击与弹层确认都读它 */
    let segmentSelection = null;
    /** 最近一次 AI 改写结果 */
    let segmentResult = null;
    /** 退出、切页或关闭弹层即使尚有模型响应，也不能重新打开全局浮层。 */
    let segmentRequestToken = 0;
    /**
     * 进入编辑态时的正文快照：用于判断是否有未保存改动（返回目录前的丢弃确认）。
     */
    let chapterSnapshotOnEnter = null;
    /** 阅读态下是否有未保存的段落级改动（工具条改完不强制进编辑态，靠它提示保存） */
    let chapterHasUnsavedEdits = false;

    const SEGMENT_MIN_CHARS = 8;      // 太短的选中（几个字）不值得花一次模型调用
    const SEGMENT_MAX_CHARS = 2000;   // 过长就不是"段落"了，引导用户改用整章修订
    const SEGMENT_CONTEXT = 600;      // 与后端 CONTEXT_CHARS 对齐

    const SEGMENT_ACTION_LABELS = { polish: '润色', expand: '扩写', continue: '续写' };

    function hideSegmentToolbar() {
        if (segmentToolbar) segmentToolbar.classList.add('hidden');
    }

    /** 切换章节/进入编辑态时必须清掉旧选中，否则用户在新章里选一点就会沿用旧片段 */
    function resetSegmentSelection() {
        segmentSelection = null;
        hideSegmentToolbar();
    }

    /**
     * 阅读态选中结束时决定是否显示工具条。
     * 用 selection 的 client rect 定位（相对视口，配合 position:fixed）。
     */
    function maybeShowSegmentToolbar() {
        if (!segmentToolbar) return;
        if (!isBookChapterVisible()) {
            resetSegmentSelection();
            return;
        }
        // 编辑态不显示：contenteditable 里选字是常规编辑动作
        if (contentEdit && !contentEdit.classList.contains('hidden')) {
            resetSegmentSelection();
            return;
        }
        if (contentReadonly.classList.contains('hidden')) {
            resetSegmentSelection();
            return;
        }
        const sel = window.getSelection();
        if (!sel || sel.rangeCount === 0 || sel.isCollapsed) {
            hideSegmentToolbar();
            return;
        }
        const range = sel.getRangeAt(0);
        const selection = chapterSegmentAtRange(contentReadonly, range);
        const text = selection?.text;
        if (!text || text.trim().length < SEGMENT_MIN_CHARS) {
            hideSegmentToolbar();
            return;
        }
        const full = contentReadonly.textContent || '';
        const start = selection.start;
        if (text.length > SEGMENT_MAX_CHARS) {
            hideSegmentToolbar();
            showToast('选中过长（' + text.length + ' 字），请缩短到 ' + SEGMENT_MAX_CHARS + ' 字以内，或用整章编辑');
            return;
        }

        segmentSelection = {
            text: text,
            start: start,
            end: start + text.length,
            before: start > 0 ? full.slice(Math.max(0, start - SEGMENT_CONTEXT), start) : '',
            after: full.slice(start + text.length, start + text.length + SEGMENT_CONTEXT),
        };

        const rect = range.getBoundingClientRect();
        segmentToolbar.classList.remove('hidden');
        // 先显示再量尺寸：隐藏状态下量不到宽高
        const tw = segmentToolbar.offsetWidth;
        const th = segmentToolbar.offsetHeight;
        let left = rect.left + rect.width / 2 - tw / 2;
        let top = rect.top - th - 8;   // 默认放在选中区上方
        if (top < 8) top = rect.bottom + 8;   // 顶部空间不足则放下方
        left = Math.max(8, Math.min(left, window.innerWidth - tw - 8));
        segmentToolbar.style.left = left + 'px';
        segmentToolbar.style.top = top + 'px';
    }

    function openSegmentDialog(action, result) {
        segmentResult = result;
        segmentDialogTitle.textContent = SEGMENT_ACTION_LABELS[action] + '结果';
        segmentOriginal.textContent = segmentSelection ? segmentSelection.text : '';
        // 续写是"追加"语义：右栏展示"原文 + 新增"的最终效果，否则用户只看到新增的几句、
        // 不知道应用后会变成什么样。润色/扩写是"替换"语义：右栏就是模型回传的完整段落。
        // ⚠️ fallback 时 editedText 就是原文本身，不能再拼一次（否则预览里原文出现两遍）
        segmentEdited.textContent = result.editedText || '';
        if (action === 'continue' && !result.fallback && result.editedText && segmentSelection) {
            segmentEdited.textContent = segmentSelection.text + result.editedText;
            segmentDialogTitle.textContent = '续写结果（原文保留，新内容追加在后）';
        }
        if (result.fallback) {
            segmentNote.textContent = result.note || '模型未返回可用内容，正文保持不变';
            segmentNote.classList.remove('hidden');
            btnSegmentApply.disabled = true;
        } else {
            segmentNote.classList.add('hidden');
            btnSegmentApply.disabled = false;
        }
        segmentDialog.classList.remove('hidden');
    }

    function closeSegmentDialog() {
        ++segmentRequestToken;
        segmentDialog.classList.add('hidden');
        segmentResult = null;
        hideSegmentToolbar();
    }

    function chapterSegmentAtRange(root, range) {
        if (!root.contains(range.startContainer) || !root.contains(range.endContainer)) return null;
        const prefix = range.cloneRange();
        prefix.selectNodeContents(root);
        prefix.setEnd(range.startContainer, range.startOffset);
        return { start: prefix.toString().length, text: range.toString() };
    }

    /** 采用改写：替换/追加到阅读区，同步编辑框并等待保存。 */
    function applySegmentResult() {
        if (!segmentResult || !segmentSelection) return;
        const continuing = segmentResult.action === 'continue';
        const full = contentReadonly.textContent || '';
        if (full.slice(segmentSelection.start, segmentSelection.end) !== segmentSelection.text) {
            closeSegmentDialog();
            showToast('正文已变化，请重新选择要处理的片段');
            return;
        }
        // 续写是"追加"语义：保留原文，把新内容接在选中片段之后；
        // 润色/扩写是"替换"语义：模型回传的是完整段落，直接替换选中片段。
        // 两种语义必须分开——统一按替换处理会把续写的原句删掉，统一按追加处理会让改写内容重复。
        const inserted = continuing
            ? segmentSelection.text + segmentResult.editedText
            : segmentResult.editedText;
        const replaced = full.slice(0, segmentSelection.start)
            + inserted
            + full.slice(segmentSelection.end);
        contentReadonly.textContent = replaced;
        // 编辑框同步：用户接下来点「编辑」时看到的就是替换后的正文
        if (contentEdit) contentEdit.textContent = replaced;
        // 段落改写同样改变了正文：旧高亮区间失效，卡片改为提示重新定位
        invalidateChapterLocate();
        closeSegmentDialog();

        // 关键：采用后**留在阅读态**，不进入 contenteditable 编辑态。
        // 之前强制进编辑态，而编辑态会禁用浮动工具条（maybeShowSegmentToolbar 首道判断），
        // 留在阅读态可继续选中其他段落，无需先保存才再次使用工具条。
        // 现在正文已就地更新，可以继续选中别的段落连续操作；需要手改时再点「编 辑」。
        markChapterDirty();

        showToast(continuing
            ? '已追加续写（若新增情节，建议点「保存并重建记忆」；普通保存只写回正文）'
            : '已替换选中片段（记得点「保 存」写回）');
    }

    /**
     * 标记本章有未保存的改动：显示「保 存」按钮，但不切到 contenteditable。
     * 段落级编辑的连续操作需要留在阅读态（工具条只在阅读态可用）。
     */
    function markChapterDirty() {
        chapterHasUnsavedEdits = true;
        syncChapterSaveButton();
        if (btnEdit) btnEdit.classList.remove('hidden');   // 「编辑」仍可用，供用户手改
        if (saveResult) {
            saveResult.className = 'save-result warning';
            saveResult.textContent = '有未保存的改动（点「保 存」写回章节）';
            saveResult.classList.remove('hidden');
        }
    }

    /**
     * 保存按钮显隐唯一驱动点：有未保存改动 → 显示且可点；已保存/取消/换章 → 隐藏。
     * 之前按钮显隐是各处分支直接写死，chapterHasUnsavedEdits 标记形同虚设。
     */
    function syncChapterSaveButton() {
        if (!btnSave) return;
        // 显隐只看未保存改动；请求期间由统一控件同步负责禁用，二者不要相互覆盖。
        var hidden = !chapterHasUnsavedEdits && contentEdit.classList.contains('hidden');
        btnSave.classList.toggle('hidden', hidden);
        btnSaveRebuild.classList.toggle('hidden', hidden);
    }

    /** 调用后端做一次段落编辑 */
    function runSegmentEdit(action) {
        if (!segmentSelection || !isBookChapterVisible()) return;
        const requestToken = ++segmentRequestToken;
        if (!currentStoryDir || !currentChapterNo) {
            showToast('请先打开一章正文');
            return;
        }
        const label = SEGMENT_ACTION_LABELS[action] || action;
        hideSegmentToolbar();
        segmentDialogTitle.textContent = label + '中…';
        segmentOriginal.textContent = segmentSelection.text;
        segmentEdited.textContent = '';
        segmentNote.textContent = '正在调用模型，通常十几秒…';
        segmentNote.classList.remove('hidden');
        btnSegmentApply.disabled = true;
        segmentDialog.classList.remove('hidden');

        fetchJson('/api/stories/' + encodeURIComponent(currentStoryDir)
                + '/chapters/' + currentChapterNo + '/segment-edit', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                action: action,
                selectedText: segmentSelection.text,
                contextBefore: segmentSelection.before,
                contextAfter: segmentSelection.after,
            })
        })
        .then(function (res) {
            if (requestToken !== segmentRequestToken || !isBookChapterVisible()) return;
            openSegmentDialog(action, res);
        })
        .catch(function (err) {
            if (requestToken !== segmentRequestToken || !isBookChapterVisible()) return;
            segmentNote.textContent = label + '失败：' + err.message;
            segmentNote.classList.remove('hidden');
            btnSegmentApply.disabled = true;
        });
    }

    if (segmentToolbar) {
        segmentToolbar.querySelectorAll('button[data-action]').forEach(function (btn) {
            btn.addEventListener('mousedown', function (e) {
                // 阻止默认：否则按下时选区被清空，工具条位置会跳
                e.preventDefault();
            });
            btn.addEventListener('click', function () {
                runSegmentEdit(btn.getAttribute('data-action'));
            });
        });
    }

    // 选区变化：拖动结束（mouseup / touchend / keyup）才判定，避免拖动过程中反复弹条
    ['mouseup', 'touchend', 'keyup'].forEach(function (evt) {
        document.addEventListener(evt, function (e) {
            // 点在工具条自身时不重新判定（否则会先隐藏再显示，按钮点不中）
            if (segmentToolbar && segmentToolbar.contains(e.target)) return;
            if (segmentDialog && !segmentDialog.classList.contains('hidden')) return;
            // 延迟一帧：selection 在事件回调里可能还没最终确定
            setTimeout(maybeShowSegmentToolbar, 0);
        });
    });

    // 滚动时收起：工具条是 fixed 定位，滚动后与选区脱位
    window.addEventListener('scroll', hideSegmentToolbar, true);
    // 点击正文以外区域收起
    document.addEventListener('mousedown', function (e) {
        if (segmentToolbar && !segmentToolbar.classList.contains('hidden')
                && !segmentToolbar.contains(e.target)) {
            hideSegmentToolbar();
        }
    });

    if (btnSegmentClose) btnSegmentClose.addEventListener('click', closeSegmentDialog);
    if (btnSegmentDiscard) btnSegmentDiscard.addEventListener('click', closeSegmentDialog);
    if (btnSegmentApply) btnSegmentApply.addEventListener('click', applySegmentResult);

    // ===== 模型接入设置 =====
    const llmConfigForm = document.getElementById('llm-config-form');
    const llmStatusDiv = document.getElementById('llm-config-status');
    const btnSaveLlmConfig = document.getElementById('btn-save-llm-config');
    const btnResetLlmConfig = document.getElementById('btn-reset-llm-config');
    const inputBaseUrl = document.getElementById('llm_baseUrl');
    const inputApiKey = document.getElementById('llm_apiKey');
    const inputModel = document.getElementById('llm_model');
    const inputMaxTokens = document.getElementById('llm_maxTokens');
    const inputAuthMode = document.getElementById('llm_authMode');
    const chatGptPanel = document.getElementById('chatgpt-auth-panel');
    const chatGptStatus = document.getElementById('chatgpt-auth-status');
    const btnChatGptLogin = document.getElementById('btn-chatgpt-login');
    const btnChatGptLogout = document.getElementById('btn-chatgpt-logout');
    const chatGptModelOptions = document.getElementById('chatgpt-model-options');
    const sceneMatrixDiv = document.getElementById('scene-matrix');
    const sceneUnifiedNote = document.getElementById('scene-unified-note');
    const sceneStatusDiv = document.getElementById('scene-config-status');
    const btnSaveSceneConfig = document.getElementById('btn-save-scene-config');
    const btnResetSceneConfig = document.getElementById('btn-reset-scene-config');
    const inputSceneApiEnabled = document.getElementById('scene_api_enabled');
    const sceneApiHint = document.getElementById('scene-api-hint');
    // 中转站（供应商注册表）：全局下拉选用 + 独立管理卡
    const inputProvider = document.getElementById('llm_provider');
    const inputManualToggle = document.getElementById('llm_manual_toggle');
    const manualPanel = document.getElementById('llm-manual-panel');
    const providerListDiv = document.getElementById('provider-list');
    const providerStatusDiv = document.getElementById('provider-status');
    const inputProviderName = document.getElementById('provider_name');
    const inputProviderBaseUrl = document.getElementById('provider_baseUrl');
    const inputProviderProtocol = document.getElementById('provider_protocol');
    const inputProviderApiKey = document.getElementById('provider_apiKey');
    const inputProtocol = document.getElementById('llm_protocol');
    const btnSaveProvider = document.getElementById('btn-save-provider');
    const btnProviderCancel = document.getElementById('btn-cancel-provider');
    const btnTestProvider = document.getElementById('btn-test-provider');
    const providerFormWrap = document.getElementById('provider-form-wrap');
    const btnToggleProviderForm = document.getElementById('btn-toggle-provider-form');
    const btnCloseProviderForm = document.getElementById('btn-close-provider-form');
    const settingsSummaryStatus = document.getElementById('settings-summary-status');
    const settingsSummaryModel = document.getElementById('settings-summary-model');
    const settingsSummaryScenes = document.getElementById('settings-summary-scenes');
    const settingsSummaryRetrieval = document.getElementById('settings-summary-retrieval');
    const settingsNavAccessDot = document.getElementById('settings-nav-access-dot');
    const settingsNavPipelineBadge = document.getElementById('settings-nav-pipeline-badge');
    const settingsNavScenesBadge = document.getElementById('settings-nav-scenes-badge');
    const settingsNavRetrievalBadge = document.getElementById('settings-nav-retrieval-badge');

    function setProviderFormOpen(open) {
        if (!providerFormWrap) return;
        providerFormWrap.classList.toggle('hidden', !open);
        if (btnToggleProviderForm) {
            btnToggleProviderForm.textContent = open ? '收起表单' : '+ 添加中转站';
        }
    }

    if (btnToggleProviderForm) {
        btnToggleProviderForm.addEventListener('click', function () {
            if (!providerFormWrap) return;
            const willOpen = providerFormWrap.classList.contains('hidden');
            if (willOpen) {
                exitProviderEditing(true);
                setProviderFormOpen(true);
                if (inputProviderName) inputProviderName.focus();
            } else {
                exitProviderEditing();
            }
        });
    }
    if (btnCloseProviderForm) {
        btnCloseProviderForm.addEventListener('click', function () {
            exitProviderEditing();
        });
    }
    /** 编辑态：正在改的中转站 id（null=新增） */
    let editingProviderId = null;
    /** 已保存的中转站（id → {name, baseUrl, hasKey, apiKeyMasked}），全表提交的底稿 */
    let savedProviders = [];
    /** 模型名（小写）→ 缓存目录中提供它的中转站名列表，不代表实际调用路由 */
    let providerModelOwners = Object.create(null);
    const providerModelRequests = new Map();
    const providerModelStates = new Map();
    let chatGptModels = [];
    let chatGptModelsState = 'idle';
    let chatGptModelsRequest = null;

    function providerStatus(msg, type) {
        providerStatusDiv.textContent = msg;
        providerStatusDiv.classList.remove('hidden');
        providerStatusDiv.classList.toggle('has-config', type === 'ok' || type === 'error');
        providerStatusDiv.style.borderColor = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
        providerStatusDiv.style.color = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
    }

    function renderProviders(data) {
        savedProviders = data.providers || [];
        // 保留用户界面上尚未保存的站选择：拉取模型后会重拉配置视图，
        // 若直接用后端 providerId（还是 null，因为没点保存）覆盖，
        // 用户刚选中的站会被静默清空——下拉随之退回"全站混列"状态
        const pendingProviderId = inputProvider ? inputProvider.value : '';
        rebuildProviderModelOwners();
        // 全局下拉：只列中转站（手动地址收进折叠区，选中"手动模式"开关时才用）；
        // 非 openai 协议的站在名称上带标记，避免同站名不同协议时选错
        inputProvider.innerHTML = (savedProviders.length
            ? ''
            : '<option value="">— 请先在中转站管理里添加 —</option>')
            + savedProviders.map(function (p) {
                const tag = p.protocol && p.protocol !== 'openai' ? ' [' + esc(p.protocol) + ']' : '';
                return '<option value="' + esc(p.id) + '">' + esc(p.name || p.id) + tag + '（' + esc(p.baseUrl || '') + '）</option>';
            }).join('');
        // 后端有值以它为准（已保存的全局引用）；后端为空但界面上有未保存的选择则保留
        inputProvider.value = data.providerId || pendingProviderId || '';
        renderProviderList();
        refreshModelDropdown();
    }

    /** 缓存归属按站去重：同一站的大小写重复模型不能被误标为多站 */
    function rebuildProviderModelOwners() {
        providerModelOwners = Object.create(null);
        savedProviders.forEach(function (p) {
            const seen = new Set();
            (p.models || []).forEach(function (m) {
                const key = String(m).toLowerCase();
                if (seen.has(key)) return;
                seen.add(key);
                (providerModelOwners[key] = providerModelOwners[key] || []).push(p.name || p.id);
            });
        });
    }

    /**
     * 手动模式开关：默认收起地址密钥输入。中转站已选中时打开手动模式无意义
     * （优先级低于站，填了也不生效），故切到手动模式时把站选择清空并提示
     */
    function syncManualMode() {
        const manual = inputManualToggle.checked;
        manualPanel.classList.toggle('hidden', !manual);
        // 手动模式下中转站选择无意义（两套地址只能二选一）；ChatGPT 模式下全部禁用
        inputProvider.disabled = manual || inputAuthMode.value === 'chatgpt';
        if (manual) {
            inputProvider.value = '';
        }
        return manual;
    }

    /** 用户主动切回中转站模式时清掉手动地址（渲染回显时不调用，否则会把刚填的值清掉） */
    function clearManualFieldsOnLeavingManualMode() {
        if (!inputManualToggle.checked) {
            inputBaseUrl.value = '';
            inputApiKey.value = '';
        }
    }

    /** 限定站时标所选站；合并目录的标注只表示缓存归属，不表示调用路由 */
    function providerOwnerPrefix(modelName, providerId) {
        if (!modelName) return '';
        if (providerId) {
            const provider = savedProviders.find(function (p) { return p.id === providerId; });
            return ((provider && provider.name) || providerId) + '·';
        }
        const owners = providerModelOwners[String(modelName).toLowerCase()];
        if (!owners || !owners.length) return '';
        return (owners.length === 1 ? owners[0] : '多站可用') + '·';
    }

    function providerOwnerTitle(modelName, providerId) {
        if (!modelName) return '';
        if (providerId) {
            const provider = savedProviders.find(function (p) { return p.id === providerId; });
            return '模型列表来自中转站「' + ((provider && provider.name) || providerId) + '」，实际调用以保存后的配置为准';
        }
        const owners = providerModelOwners[String(modelName).toLowerCase()];
        return owners && owners.length
            ? '缓存目录中提供此模型的中转站：' + owners.join('、') + '；仅表示模型名可用，不代表同时调用或实际路由'
            : '';
    }

    function renderProviderList() {
        if (!providerListDiv) return;
        if (!savedProviders.length) {
            providerListDiv.innerHTML = '<p class="empty-hint">还没有登记中转站。点右上角「+ 添加中转站」，填好名称与地址后保存。</p>';
            return;
        }
        providerListDiv.innerHTML = savedProviders.map(function (p) {
            const keyText = p.hasKey ? 'Key：' + (p.apiKeyMasked || '已掩码') : '未配 Key';
            const selected = inputProvider.value === p.id ? ' <span class="scene-badge scene-badge-on">全局使用中</span>' : '';
            const protocol = p.protocol && p.protocol !== 'openai'
                ? ' <span class="scene-badge">' + esc(p.protocol) + '</span>' : '';
            return '<div class="scene-row asset-row-provider" data-provider-id="' + esc(p.id) + '">'
                + '<div class="scene-name"><b>' + esc(p.name || p.id) + '</b>' + protocol
                + '<span class="scene-key">' + esc(p.baseUrl || '') + '</span>' + selected + '</div>'
                + '<div class="scene-static"><span class="mono">' + esc(keyText) + '</span></div>'
                + '<button type="button" class="btn-secondary scene-clear" data-act="fetch">获取模型</button>'
                + '<button type="button" class="btn-secondary scene-clear" data-act="edit">编辑</button>'
                + '<button type="button" class="btn-secondary scene-clear" data-act="delete">删除</button>'
                + '</div>';
        }).join('');
        providerListDiv.querySelectorAll('[data-act]').forEach(function (btn) {
            btn.addEventListener('click', function () {
                const row = btn.closest('[data-provider-id]');
                const id = row.getAttribute('data-provider-id');
                const act = btn.getAttribute('data-act');
                if (act === 'fetch') fetchProviderModels(id);
                if (act === 'edit') startEditProvider(id);
                if (act === 'delete') deleteProvider(id);
            });
        });
    }

    /** 全表提交注册表：editingProviderId 的条目带表单值（apiKey 留空=保留现有），其余条目原样回传（不带 apiKey=保留） */
    function saveProvider() {
        const name = inputProviderName.value.trim();
        const baseUrl = inputProviderBaseUrl.value.trim();
        const apiKey = inputProviderApiKey.value.trim();
        if (!baseUrl) { providerStatus('Base URL 不能为空', 'error'); return; }
        const id = editingProviderId || ('p-' + Date.now().toString(36));
        const providers = {};
        savedProviders.forEach(function (p) {
            if (p.id === id) return;   // 编辑态：旧条目由下方新值整体顶替
            providers[p.id] = { name: p.name || p.id, baseUrl: p.baseUrl, protocol: p.protocol || 'openai' };
        });
        providers[id] = { name: name || id, baseUrl: baseUrl, protocol: inputProviderProtocol.value || 'openai' };
        if (apiKey) providers[id].apiKey = apiKey;
        btnSaveProvider.disabled = true;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ providers: providers })
        })
        .then(function (data) {
            renderProviders(data);
            exitProviderEditing();
            providerStatus('中转站已保存：' + (name || id) + '。到上方「模型接入」的中转站下拉选用它。', 'ok');
            showToast('中转站已保存');
        })
        .catch(function (err) { providerStatus('保存失败：' + err.message, 'error'); })
        .finally(function () { btnSaveProvider.disabled = false; });
    }

    /** 退出编辑态回「新增」模式：清表单、复位按钮、隐藏取消。保存成功与取消编辑共用 */
    function exitProviderEditing(keepOpen) {
        editingProviderId = null;
        inputProviderName.value = '';
        inputProviderBaseUrl.value = '';
        if (inputProviderProtocol) inputProviderProtocol.value = 'openai';
        inputProviderApiKey.value = '';
        inputProviderApiKey.placeholder = 'sk-...';
        btnSaveProvider.textContent = '添加中转站';
        btnProviderCancel.classList.add('hidden');
        if (!keepOpen) setProviderFormOpen(false);
    }

    function startEditProvider(id) {
        const p = savedProviders.find(function (x) { return x.id === id; });
        if (!p) return;
        editingProviderId = id;
        setProviderFormOpen(true);
        inputProviderName.value = p.name || '';
        inputProviderBaseUrl.value = p.baseUrl || '';
        if (inputProviderProtocol) inputProviderProtocol.value = p.protocol || 'openai';
        inputProviderApiKey.value = '';
        inputProviderApiKey.placeholder = p.hasKey ? '已配置（' + (p.apiKeyMasked || '已掩码') + '），留空保留' : 'sk-...';
        // 编辑态显式化：保存按钮只管改这一条，想加新站先「取消编辑」——
        // 否则"以为是添加、实际顶掉了被编辑条目"，列表看起来就像不能同时存多个中转站
        btnSaveProvider.textContent = '保存修改（' + (p.name || id) + '）';
        btnProviderCancel.classList.remove('hidden');
        providerStatus('正在编辑 ' + (p.name || id) + '：改完点「保存修改」。要添加新中转站请先点「取消编辑」。', 'ok');
        if (providerFormWrap && providerFormWrap.scrollIntoView) {
            providerFormWrap.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
        }
    }

    function deleteProvider(id) {
        const p = savedProviders.find(function (x) { return x.id === id; });
        if (!p) return;
        // 该站被场景/兜底引用时，删除必须连同引用一起清：否则后端会拒绝保存
        // （悬空引用会让界面显示"已选站"、实际走别的端点）
        const affectedScenes = scenesReferencing(id);
        const affectedFallback = fallbackReferences(id);
        let warn = '删除中转站「' + (p.name || id) + '」？它的地址密钥将从本机移除。';
        if (affectedScenes.length) {
            warn += '\n\n以下场景正在使用它，将被重置为「跟随全局」：\n· '
                + affectedScenes.map(function (s) { return s.label; }).join('\n· ');
        }
        if (affectedFallback) warn += '\n\n兜底模型也引用了它，将重置为「跟随主模型」。';
        if (!window.confirm(warn)) return;

        const providers = {};
        savedProviders.forEach(function (x) {
            if (x.id !== id) providers[x.id] = { name: x.name || x.id, baseUrl: x.baseUrl, protocol: x.protocol || 'openai' };
        });
        const body = { providers: providers };
        if (inputProvider.value === id) body.providerId = '';
        // 定点解除该站在全局/场景/兜底的引用，后端保留其它所有覆盖字段。
        // 不能在这里重提 body.scenes：后端对非空 scenes 是全量替换，只提交受影响行
        // 会连带清空其它场景的模型/Tokens/温度覆盖。
        if (affectedScenes.length || affectedFallback) body.detachProviderId = id;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        })
        .then(function (data) {
            renderLlmConfig(data);
            providerStatus('中转站已删除：' + (p.name || id)
                + (affectedScenes.length ? '（' + affectedScenes.length + ' 个场景已重置为跟随全局）' : ''), 'ok');
            showToast('中转站已删除');
        })
        .catch(function (err) { providerStatus('删除失败：' + err.message, 'error'); });
    }

    /** 当前矩阵里引用了该站的场景（仅用于删除前的影响范围提示） */
    function scenesReferencing(providerId) {
        const out = [];
        sceneMatrixDiv.querySelectorAll('.scene-row[data-scene-key]').forEach(function (rowEl) {
            const select = rowEl.querySelector('[data-field="providerId"]');
            if (!select || select.value !== providerId) return;
            const key = rowEl.getAttribute('data-scene-key');
            const labelEl = rowEl.querySelector('.scene-name b');
            out.push({ key: key, label: labelEl ? labelEl.textContent : key });
        });
        return out;
    }

    /** 兜底是否引用了该站（仅用于删除前的影响范围提示） */
    function fallbackReferences(providerId) {
        return inputFallbackProvider && inputFallbackProvider.value === providerId;
    }

    /** 模型下拉选项：当前来源的模型填入共享容器（全局/场景/兜底输入框共用） */
    function setModelOptions(models) {
        // 去重，保留目录声明顺序。
        const existing = new Set();
        Array.from(chatGptModelOptions.querySelectorAll('.model-option')).forEach(function (el) {
            existing.add(el.dataset.value);
        });
        (models || []).forEach(function (m) {
            if (existing.has(m)) return;
            const opt = document.createElement('div');
            opt.className = 'model-option';
            opt.dataset.value = m;
            // 归属标注由 refreshModelOwnerTags 统一渲染（新增与已存在的选项同一套逻辑）
            opt.appendChild(document.createTextNode(m));
            // 点击选中：填入当前聚焦的输入框并关闭下拉
            opt.addEventListener('click', function () {
                if (currentModelInput) {
                    currentModelInput.value = m;
                    currentModelInput.dispatchEvent(new Event('input', { bubbles: true }));
                }
                hideModelDropdown();
            });
            chatGptModelOptions.appendChild(opt);
            existing.add(m);
        });
    }

    /** 全局模型来源：手动模式与 ChatGPT 模式不引用中转站目录 */
    function activeProviderId() {
        if (inputManualToggle.checked || inputAuthMode.value === 'chatgpt') return null;
        return (inputProvider && inputProvider.value) || null;
    }

    /** 某站已缓存的模型名（未知/无缓存返回空表） */
    function modelsOfProvider(providerId) {
        if (!providerId) return [];
        const p = savedProviders.find(function (x) { return x.id === providerId; });
        return p && p.models ? p.models : [];
    }

    /** 按来源重建共享下拉，每次先清旧选项，绝不在无缓存时借用其他站的列表 */
    function rebuildModelOptionsForProvider(providerId) {
        currentDropdownProviderId = providerId || null;
        currentDropdownSource = providerId ? 'provider' : 'cached';
        const models = providerId ? modelsOfProvider(providerId) : cachedModelNames();
        chatGptModelOptions.innerHTML = '';
        setModelOptions(models);
        refreshModelOwnerTags();
        if (!models.length) {
            const state = providerModelStates.get(providerId);
            const message = state === 'loading' ? '正在获取所选中转站的模型…'
                : state === 'error' ? '模型列表获取失败，可重试或手动输入模型名'
                : providerId ? '该站暂无模型列表，可重新获取或手动输入模型名'
                : '暂无已缓存模型，可手动输入模型名';
            showModelDropdownMessage(message, providerId && state !== 'loading'
                ? function () { fetchProviderModels(providerId); } : null);
        }
    }

    /** 全部已缓存模型名（去重，保持各站声明顺序） */
    function cachedModelNames() {
        const all = [];
        savedProviders.forEach(function (p) {
            (p.models || []).forEach(function (m) {
                if (all.indexOf(m) < 0) all.push(m);
            });
        });
        return all;
    }

    /** 每站分别去重；空目录和失败不在每次聚焦时反复请求，由用户显式重试 */
    function ensureProviderModels(providerId) {
        if (!providerId || inputAuthMode.value === 'chatgpt') return Promise.resolve();
        if (providerModelRequests.has(providerId)) return providerModelRequests.get(providerId);
        if (modelsOfProvider(providerId).length || providerModelStates.has(providerId)) return Promise.resolve();
        return fetchProviderModels(providerId);
    }

    function showModelDropdownMessage(message, retry) {
        const status = document.createElement('div');
        status.className = 'model-dropdown-status';
        status.appendChild(document.createTextNode(message));
        if (retry) {
            const button = document.createElement('button');
            button.type = 'button';
            button.className = 'btn-secondary';
            button.textContent = '重新获取';
            button.addEventListener('click', function (event) {
                // 刷新会移除当前按钮；阻止冒泡，避免被页面点击监听误判为点在下拉外。
                event.stopPropagation();
                retry();
            });
            status.appendChild(button);
        }
        chatGptModelOptions.appendChild(status);
    }

    /** 限定站的选项标该站，只有未限定站的合并目录才展示多站归属 */
    function refreshModelOwnerTags() {
        Array.from(chatGptModelOptions.querySelectorAll('.model-option')).forEach(function (opt) {
            const model = opt.dataset.value;
            const label = currentDropdownSource === 'chatgpt' ? ''
                : providerOwnerPrefix(model, currentDropdownProviderId);
            let tag = opt.querySelector('.owner-tag');
            if (!label) {
                if (tag) tag.remove();
                opt.removeAttribute('title');
                return;
            }
            if (!tag) {
                tag = document.createElement('span');
                tag.className = 'owner-tag';
                opt.insertBefore(tag, opt.firstChild);
            }
            tag.textContent = label;
            opt.title = providerOwnerTitle(model, currentDropdownProviderId);
        });
    }

    // ===== 自定义模型下拉：显示/隐藏/过滤/键盘导航 =====
    let currentModelInput = null;
    let modelDropdownVisible = false;
    let currentDropdownProviderId = null;
    let currentDropdownSource = 'cached';

    /** 场景开关只控制端点；兜底手动地址及旧版场景地址不假装引用全局站 */
    function owningProviderOf(input) {
        if (!input) return { providerId: null, scoped: false };
        const row = input.closest('[data-scene-key]');
        if (row && inputSceneApiEnabled.checked) {
            const sel = row.querySelector('[data-field="providerId"]');
            const value = sel ? String(sel.value || '') : '';
            if (value) return { providerId: value === '__legacy__' ? null : value, scoped: true };
        }
        if (input === inputFallbackModel) {
            if (inputFallbackManualToggle.checked) return { providerId: null, scoped: true };
            const value = inputFallbackProvider ? String(inputFallbackProvider.value || '') : '';
            if (value) return { providerId: value === '__legacy__' ? null : value, scoped: true };
        }
        return { providerId: null, scoped: false };
    }

    function modelSourceOf(input) {
        if (inputAuthMode.value === 'chatgpt') return { kind: 'chatgpt', providerId: null };
        const owning = owningProviderOf(input);
        const providerId = owning.scoped ? owning.providerId : activeProviderId();
        return { kind: providerId ? 'provider' : 'cached', providerId: providerId };
    }

    /** 异步结果只更新当前输入的来源，不沿用请求发起时的站或其他输入框的站 */
    function refreshModelDropdown(loadMissing) {
        if (!modelDropdownVisible || !currentModelInput) return;
        const source = modelSourceOf(currentModelInput);
        if (source.kind === 'chatgpt') {
            currentDropdownProviderId = null;
            currentDropdownSource = 'chatgpt';
            chatGptModelOptions.innerHTML = '';
            setModelOptions(chatGptModels);
            if (!chatGptModels.length) {
                showModelDropdownMessage(chatGptModelsState === 'loading' ? '正在获取 ChatGPT 模型…'
                    : chatGptModelsState === 'error' ? 'ChatGPT 模型列表获取失败，可重试或手动输入模型名'
                    : '暂无 ChatGPT 模型，请确认已登录或手动输入模型名',
                chatGptModelsState === 'loading' ? null : loadChatGptModels);
            }
            if (loadMissing && chatGptModelsState === 'idle') loadChatGptModels();
        } else {
            rebuildModelOptionsForProvider(source.providerId);
            if (loadMissing && source.providerId) ensureProviderModels(source.providerId);
        }
        filterModelOptions(currentModelInput.value);
    }

    function showModelDropdown(input) {
        currentModelInput = input;
        // 用 fixed + getBoundingClientRect 定位，基准恒定为视口。
        const rect = input.getBoundingClientRect();
        chatGptModelOptions.style.left = rect.left + 'px';
        chatGptModelOptions.style.top = (rect.bottom + 4) + 'px';
        chatGptModelOptions.style.width = Math.max(rect.width, 260) + 'px';
        chatGptModelOptions.classList.add('visible');
        modelDropdownVisible = true;
        refreshModelDropdown(true);
    }

    function hideModelDropdown() {
        chatGptModelOptions.classList.remove('visible');
        modelDropdownVisible = false;
        currentModelInput = null;
    }

    function filterModelOptions(query) {
        const q = (query || '').toLowerCase();
        Array.from(chatGptModelOptions.querySelectorAll('.model-option')).forEach(function (el) {
            const match = !q || el.dataset.value.toLowerCase().includes(q);
            el.style.display = match ? '' : 'none';
        });
    }

    // 输入框聚焦/输入时显示并过滤
    function bindModelInput(input) {
        if (!input || input._modelBound) return;
        input._modelBound = true;
        input.addEventListener('focus', function () { showModelDropdown(input); });
        input.addEventListener('input', function () {
            if (!modelDropdownVisible) showModelDropdown(input);
            filterModelOptions(input.value);
        });
        // 键盘导航：上下选择、回车确认、ESC 关闭
        input.addEventListener('keydown', function (e) {
            if (!modelDropdownVisible) return;
            const options = Array.from(chatGptModelOptions.querySelectorAll('.model-option'))
                .filter(function (el) { return el.style.display !== 'none'; });
            if (!options.length) return;
            let activeIdx = options.findIndex(function (el) { return el.classList.contains('active'); });
            if (e.key === 'ArrowDown') {
                e.preventDefault();
                activeIdx = Math.min(activeIdx + 1, options.length - 1);
                options.forEach(function (el, i) { el.classList.toggle('active', i === activeIdx); });
                options[activeIdx].scrollIntoView({ block: 'nearest' });
            } else if (e.key === 'ArrowUp') {
                e.preventDefault();
                activeIdx = Math.max(activeIdx - 1, 0);
                options.forEach(function (el, i) { el.classList.toggle('active', i === activeIdx); });
                options[activeIdx].scrollIntoView({ block: 'nearest' });
            } else if (e.key === 'Enter' && activeIdx >= 0) {
                e.preventDefault();
                options[activeIdx].click();
            } else if (e.key === 'Escape') {
                hideModelDropdown();
            }
        });
    }

    // 点击页面其他区域时关闭下拉
    document.addEventListener('click', function (e) {
        if (modelDropdownVisible && !chatGptModelOptions.contains(e.target)
            && e.target !== currentModelInput) {
            hideModelDropdown();
        }
    });

    // fixed 定位的下拉不随文档滚动：滚动或缩放时重算位置，输入框滚出视口则关闭。
    function repositionOrHideDropdown() {
        if (!modelDropdownVisible || !currentModelInput) {
            return;
        }
        const rect = currentModelInput.getBoundingClientRect();
        if (rect.bottom < 0 || rect.top > window.innerHeight) {
            hideModelDropdown();
            return;
        }
        chatGptModelOptions.style.left = rect.left + 'px';
        chatGptModelOptions.style.top = (rect.bottom + 4) + 'px';
    }
    window.addEventListener('scroll', repositionOrHideDropdown, true);
    window.addEventListener('resize', repositionOrHideDropdown);

    // 绑定所有模型输入框（全局/兜底/场景矩阵动态生成的也要覆盖）
    function bindAllModelInputs() {
        bindModelInput(document.getElementById('llm_model'));
        bindModelInput(document.getElementById('fallback_model'));
        // 场景矩阵的输入框是动态生成的，用 MutationObserver 监听新增
        document.querySelectorAll('.scene-input[data-field="model"]').forEach(bindModelInput);
    }
    // 初始绑定 + 监听场景矩阵的动态新增
    bindAllModelInputs();
    const sceneMatrixObserver = new MutationObserver(bindAllModelInputs);
    const sceneMatrixEl = document.getElementById('scene-matrix');
    if (sceneMatrixEl) sceneMatrixObserver.observe(sceneMatrixEl, { childList: true, subtree: true });

    /** 拉取目录只更新该站缓存，不能顺带重绘配置表单、覆盖尚未保存的场景草稿 */
    function fetchProviderModels(providerId, baseUrl, apiKey, protocol) {
        if (providerId && providerModelRequests.has(providerId)) return providerModelRequests.get(providerId);
        const body = {};
        if (providerId) body.providerId = providerId;
        if (baseUrl) body.baseUrl = baseUrl;
        if (apiKey) body.apiKey = apiKey;
        if (protocol) body.protocol = protocol;
        const who = providerId
            ? ((savedProviders.find(function (x) { return x.id === providerId; }) || {}).name || providerId)
            : (baseUrl || '当前地址');
        if (providerId) providerModelStates.set(providerId, 'loading');
        providerStatus('正在从 ' + who + ' 获取模型列表…');
        const request = fetchJson('/api/config/llm/models', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        })
        .then(function (models) {
            if (!Array.isArray(models)) throw new Error('模型列表格式不正确');
            if (providerId) {
                const provider = savedProviders.find(function (p) { return p.id === providerId; });
                if (provider) provider.models = models.slice();
                providerModelStates.set(providerId, models.length ? 'ready' : 'empty');
                rebuildProviderModelOwners();
            }
            providerStatus('已获取 ' + models.length + ' 个模型（' + who + '）'
                + (providerId ? '，已更新该站模型目录；未保存的配置保持不变' : '，试连结果不改变已保存的中转站目录'), 'ok');
            showToast('获取到 ' + models.length + ' 个模型');
            return models;
        })
        .catch(function (err) {
            if (providerId) providerModelStates.set(providerId, 'error');
            providerStatus('获取失败（' + who + '）：' + err.message, 'error');
            showToast('模型列表获取失败：' + err.message);
        })
        .finally(function () {
            if (providerId) providerModelRequests.delete(providerId);
            refreshModelDropdown();
        });
        if (providerId) providerModelRequests.set(providerId, request);
        refreshModelDropdown();
        return request;
    }

    if (btnSaveProvider) btnSaveProvider.addEventListener('click', saveProvider);
    if (btnProviderCancel) btnProviderCancel.addEventListener('click', function () {
        exitProviderEditing();
        providerStatus('已取消编辑，回到新增模式', 'ok');
    });
    if (btnTestProvider) btnTestProvider.addEventListener('click', function () {
        const baseUrl = inputProviderBaseUrl.value.trim();
        if (!baseUrl) { providerStatus('试连前先填 Base URL', 'error'); return; }
        fetchProviderModels(null, baseUrl, inputProviderApiKey.value.trim(), inputProviderProtocol.value);
    });
    if (inputProvider) inputProvider.addEventListener('change', function () {
        // 只刷新当前打开的下拉，不能让全局切站抢占某个场景自己的模型列表。
        refreshModelDropdown(true);
        ensureProviderModels(activeProviderId());
        if (inputProvider.value) {
            const p = savedProviders.find(function (x) { return x.id === inputProvider.value; });
            llmStatusDiv.className = 'config-status';
            llmStatusDiv.textContent = '已选择中转站「' + ((p && p.name) || inputProvider.value)
                + '」，点「保 存 配 置」后生效；地址密钥协议由该站提供';
        }
    });
    if (inputManualToggle) inputManualToggle.addEventListener('change', function () {
        const manual = syncManualMode();
        if (!manual) clearManualFieldsOnLeavingManualMode();
        renderAuthMode();
        llmStatusDiv.className = 'config-status';
        llmStatusDiv.textContent = manual
            ? '手动模式：直接填下方地址与密钥（保存后不使用中转站）'
            : '已切回中转站模式：地址密钥由选中的站提供';
    });

    function renderLlmConfig(data) {
        hideModelDropdown();
        inputAuthMode.value = data.authMode || 'api-key';
        inputBaseUrl.value = data.baseUrl || '';
        if (inputProtocol) inputProtocol.value = data.protocol || 'openai';
        inputApiKey.value = '';
        inputModel.value = data.model || '';
        inputMaxTokens.value = data.maxTokens != null ? data.maxTokens : '';
        // 手动模式判定：后端没引用中转站、却存着手动地址/密钥 → 这是升级前的老配置或用户主动填的，
        // 自动展开折叠区让用户看得见（否则会以为配置丢了）
        inputManualToggle.checked = !data.providerId
            && (!!data.baseUrl || !!data.hasKey);
        renderAuthMode();
        renderProviders(data);
        if (!data.configured) {
            llmStatusDiv.className = 'config-status';
            llmStatusDiv.textContent = '当前无运行时覆盖，调用全部走本地 yml 静态配置';
        } else if (data.providerId) {
            const p = savedProviders.find(function (x) { return x.id === data.providerId; });
            llmStatusDiv.className = 'config-status has-config';
            llmStatusDiv.textContent = '运行时覆盖已生效：中转站='
                + ((p && p.name) || data.providerId)
                + ' · 模型=' + (data.model || '沿用静态');
        } else {
            llmStatusDiv.className = 'config-status has-config';
            const keyText = data.hasKey ? 'Key 已配置（' + (data.apiKeyMasked || '已掩码') + '）' : 'Key 未单独覆盖（沿用静态配置）';
            llmStatusDiv.textContent = '运行时覆盖已生效（手动模式）：Base URL=' + (data.baseUrl || '沿用静态')
                + ' · 模型=' + (data.model || '沿用静态') + ' · ' + keyText;
        }
        renderSceneMatrix(data);
        renderFallback(data);
        renderFeatureToggles(data.toggles);
        renderNarrativeConfig(data.narrative);
        renderEmbedding(data.embedding);
        renderReferenceMode(data);
        updateSettingsSummary(data);
    }

    function updateSettingsSummary(data) {
        if (!settingsSummaryStatus) return;
        const isChatGpt = (data.authMode || 'api-key') === 'chatgpt';
        const provider = data.providerId
            ? savedProviders.find(function (p) { return p.id === data.providerId; })
            : null;
        const hasAccess = isChatGpt || !!data.configured;
        settingsSummaryStatus.className = 'settings-pill ' + (hasAccess ? 'is-ok' : 'is-warn');
        settingsSummaryStatus.textContent = isChatGpt
            ? '● ChatGPT 订阅模式'
            : (data.configured ? '● 运行时覆盖生效中' : '● 使用本地默认配置');
        if (settingsNavAccessDot) {
            settingsNavAccessDot.classList.toggle('is-ok', hasAccess);
        }
        if (settingsSummaryModel) {
            const modelText = data.model || '沿用静态默认';
            const viaText = isChatGpt
                ? 'ChatGPT'
                : (provider ? (provider.name || provider.id) : (data.baseUrl ? '手动地址' : ''));
            settingsSummaryModel.textContent = viaText ? (modelText + ' · ' + viaText) : modelText;
        }
        const overriddenScenes = (data.scenes || []).filter(function (s) {
            return s.overridden || s.overrideModel || s.overrideProviderId
                || s.overrideMaxTokens != null || s.overrideTemperature != null
                || s.overrideEnableThinking != null || s.overrideReadTimeoutSeconds != null;
        }).length;
        if (settingsSummaryScenes) {
            settingsSummaryScenes.textContent = overriddenScenes + ' 项';
        }
        if (settingsNavScenesBadge) {
            settingsNavScenesBadge.textContent = overriddenScenes ? (overriddenScenes + ' 项') : '跟随全局';
        }
        const refMode = data.effectiveReferenceMode || 'llm';
        const refLabel = refMode === 'vector' ? '向量语义检索' : 'LLM 索引选择';
        if (settingsSummaryRetrieval) {
            settingsSummaryRetrieval.textContent = refLabel;
        }
        if (settingsNavRetrievalBadge) {
            settingsNavRetrievalBadge.textContent = refMode === 'vector' ? '向量' : 'LLM';
        }
        if (settingsNavPipelineBadge && data.narrative) {
            settingsNavPipelineBadge.textContent = data.narrative.effectiveRollingSingleChapter ? '单章滚动' : '批次规划';
        }
    }

    // ===== 功能开关（质量/速度档：运行时覆盖 yml 的 enabled 开关）=====
    const SCENE_HINTS = {
        'chapter-plan': '作者资料初筛、排戏和选材共用此模型',
        'chapter-content': '一次写完整幕正文，建议预留足够的输出额度',
        'chapter-rewrite': '⚑ 整章重写，思考模型单次可达 20 分钟',
        'summary': '根据定稿分章、生成摘要、更新事实并提取时间',
        'ref-select': '用于筛选参考资料，小幕选材使用排戏模型'
    };

    const featureTogglesDiv = document.getElementById('feature-toggles');
    const toggleStatus = document.getElementById('toggle-status');
    const btnSaveToggles = document.getElementById('btn-save-toggles');
    const btnResetToggles = document.getElementById('btn-reset-toggles');

    function renderFeatureToggles(toggles) {
        if (!featureTogglesDiv) return;
        if (!toggles || toggles.length === 0) {
            featureTogglesDiv.innerHTML = '<p class="empty-hint">后端未返回开关定义</p>';
            return;
        }
        featureTogglesDiv.innerHTML = toggles.map(function (t) {
            const overridden = t.overrideValue !== null && t.overrideValue !== undefined;
            const badge = overridden
                ? '<span class="scene-badge scene-badge-on">已覆盖</span>' : '';
            return '<label class="toggle-row' + (t.effectiveValue ? '' : ' toggle-off') + '" data-toggle-key="' + esc(t.key) + '">'
                + '<input type="checkbox" class="toggle-input"' + (t.effectiveValue ? ' checked' : '') + '>'
                + '<span class="toggle-main">'
                + '<span class="toggle-title">' + esc(t.label) + badge + '</span>'
                + '<span class="toggle-desc">' + esc(t.description) + '</span>'
                + '</span>'
                + '<span class="toggle-cost">' + esc(t.costHint || '') + '</span>'
                + '</label>';
        }).join('');
    }

    function collectToggles() {
        const out = {};
        featureTogglesDiv.querySelectorAll('[data-toggle-key]').forEach(function (row) {
            out[row.getAttribute('data-toggle-key')] = row.querySelector('.toggle-input').checked;
        });
        return out;
    }

    function saveToggles(toggles) {
        btnSaveToggles.disabled = true;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ toggles: toggles })
        })
        .then(function (data) {
            renderLlmConfig(data);
            toggleStatus.className = 'config-status has-config';
            toggleStatus.classList.remove('hidden');
            toggleStatus.textContent = '开关已保存并立即生效（下一章开始按新设置执行）';
        })
        .catch(function (err) {
            toggleStatus.className = 'config-status';
            toggleStatus.classList.remove('hidden');
            toggleStatus.textContent = '保存失败：' + err.message;
        })
        .finally(function () { btnSaveToggles.disabled = false; });
    }

    const togglePresetGroup = document.getElementById('toggle-preset-group');

    function syncToggleRowStates() {
        if (!featureTogglesDiv) return;
        featureTogglesDiv.querySelectorAll('[data-toggle-key]').forEach(function (row) {
            const input = row.querySelector('.toggle-input');
            if (input) row.classList.toggle('toggle-off', !input.checked);
        });
    }

    if (featureTogglesDiv) {
        featureTogglesDiv.addEventListener('change', function () {
            syncToggleRowStates();
            if (togglePresetGroup) {
                togglePresetGroup.querySelectorAll('button').forEach(function (b) { b.classList.remove('active'); });
            }
        });
    }

    if (togglePresetGroup) {
        togglePresetGroup.querySelectorAll('[data-toggle-preset]').forEach(function (btn) {
            btn.addEventListener('click', function () {
                const preset = btn.dataset.togglePreset;
                togglePresetGroup.querySelectorAll('button').forEach(function (b) {
                    b.classList.toggle('active', b === btn);
                });
                if (!featureTogglesDiv) return;
                featureTogglesDiv.querySelectorAll('[data-toggle-key]').forEach(function (row) {
                    const input = row.querySelector('.toggle-input');
                    if (!input) return;
                    const key = (row.getAttribute('data-toggle-key') || '').toLowerCase();
                    const text = (row.textContent || '').toLowerCase();
                    if (preset === 'fast') {
                        input.checked = false;
                    } else if (preset === 'quality') {
                        input.checked = true;
                    } else {
                        const isHeavy = key.includes('candidate') || key.includes('blind')
                            || text.includes('候选选优') || text.includes('盲评');
                        input.checked = !isHeavy;
                    }
                });
                syncToggleRowStates();
                showToast('已按「' + btn.textContent + '」勾选，点击「保存开关」生效');
            });
        });
    }

    if (btnSaveToggles) {
        btnSaveToggles.addEventListener('click', function () { saveToggles(collectToggles()); });
    }
    if (btnResetToggles) {
        // 空表 = 清空全部开关覆盖 → 回退 yml（程序内置）静态值
        btnResetToggles.addEventListener('click', function () { saveToggles({}); });
    }

    // ===== 写作与规划节奏（单章滚动规划运行时覆盖）=====
    const checkRollingSingleChapter = document.getElementById('narrative_rolling_single_chapter');
    const narrativeOverrideBadge = document.getElementById('narrative-override-badge');
    const narrativeConfigStatus = document.getElementById('narrative-config-status');
    const btnSaveNarrative = document.getElementById('btn-save-narrative');
    const btnResetNarrative = document.getElementById('btn-reset-narrative');

    function renderNarrativeConfig(narrative) {
        if (!checkRollingSingleChapter || !narrative) return;
        checkRollingSingleChapter.checked = !!narrative.effectiveRollingSingleChapter;
        if (narrativeOverrideBadge) {
            narrativeOverrideBadge.classList.toggle('hidden', !narrative.overridden);
            narrativeOverrideBadge.className = narrative.overridden ? 'scene-badge scene-badge-on' : 'scene-badge hidden';
        }
    }

    function saveNarrativeConfig(payload, successText) {
        if (btnSaveNarrative) btnSaveNarrative.disabled = true;
        if (btnResetNarrative) btnResetNarrative.disabled = true;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        })
        .then(function (data) {
            renderLlmConfig(data);
            if (narrativeConfigStatus) {
                narrativeConfigStatus.className = 'config-status has-config';
                narrativeConfigStatus.classList.remove('hidden');
                narrativeConfigStatus.textContent = successText;
            }
        })
        .catch(function (err) {
            if (narrativeConfigStatus) {
                narrativeConfigStatus.className = 'config-status';
                narrativeConfigStatus.classList.remove('hidden');
                narrativeConfigStatus.textContent = '保存失败：' + err.message;
            }
        })
        .finally(function () {
            if (btnSaveNarrative) btnSaveNarrative.disabled = false;
            if (btnResetNarrative) btnResetNarrative.disabled = false;
        });
    }

    if (btnSaveNarrative) {
        btnSaveNarrative.addEventListener('click', function () {
            saveNarrativeConfig({
                narrative: {
                    rollingSingleChapter: checkRollingSingleChapter ? checkRollingSingleChapter.checked : true
                }
            }, '规划节奏配置已保存');
        });
    }
    if (btnResetNarrative) {
        btnResetNarrative.addEventListener('click', function () {
            saveNarrativeConfig({ resetNarrative: true }, '已恢复默认规划节奏配置');
        });
    }

    // ===== 资料检索方式开关（运行时覆盖 llm|vector）=====
    const referenceModeForm = document.getElementById('reference-mode-form');
    const inputReferenceMode = document.getElementById('reference_mode');
    const referenceModeStatus = document.getElementById('reference-mode-status');
    const btnSaveReferenceMode = document.getElementById('btn-save-reference-mode');

    const embedCardEl = document.getElementById('embed-card');
    const embedModeBadge = document.getElementById('embed-mode-badge');

    function syncEmbedDimState() {
        if (!embedCardEl || !inputReferenceMode) return;
        const isLlm = (inputReferenceMode.value || 'llm') === 'llm';
        embedCardEl.classList.toggle('embed-dimmed', isLlm);
        if (embedModeBadge) {
            embedModeBadge.classList.toggle('hidden', !isLlm);
        }
    }

    function renderReferenceMode(data) {
        if (!referenceModeForm) return;
        // 直接回显生效值（覆盖优先，未覆盖= yml 静态值）——用户只面对 vector/llm 二选一
        inputReferenceMode.value = data.effectiveReferenceMode || 'llm';
        referenceModeStatus.className = 'config-status';
        referenceModeStatus.classList.remove('hidden');
        referenceModeStatus.textContent = data.referenceMode
            ? '运行时覆盖生效中（保存前可改回另一方式）'
            : '当前按默认配置运行，改动后保存即生效';
        syncEmbedDimState();
    }

    if (inputReferenceMode) {
        inputReferenceMode.addEventListener('change', syncEmbedDimState);
    }

    if (referenceModeForm) {
        referenceModeForm.addEventListener('submit', function (e) {
            e.preventDefault();
            btnSaveReferenceMode.disabled = true;
            fetchJson('/api/config/llm', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ referenceMode: inputReferenceMode.value })  // 空串=清除覆盖回退 yml
            })
            .then(function (data) {
                renderLlmConfig(data);
                showToast('资料检索方式已保存并生效');
            })
            .catch(function (err) {
                referenceModeStatus.className = 'config-status';
                referenceModeStatus.textContent = '保存失败：' + err.message;
                showToast('保存失败：' + err.message);
            })
            .finally(function () { btnSaveReferenceMode.disabled = false; });
        });
    }

    function renderAuthMode() {
        const chatGpt = inputAuthMode.value === 'chatgpt';
        chatGptPanel.classList.toggle('hidden', !chatGpt);
        inputMaxTokens.disabled = chatGpt;
        // 手动模式与中转站是二选一：手动模式下站选择禁用，反之地址密钥收起
        syncManualMode();
        if (chatGpt) {
            inputManualToggle.disabled = true;
            inputBaseUrl.disabled = true;
            inputApiKey.disabled = true;
            if (inputProtocol) inputProtocol.disabled = true;
        } else {
            inputManualToggle.disabled = false;
            const manual = inputManualToggle.checked;
            inputBaseUrl.disabled = !manual;
            inputApiKey.disabled = !manual;
            if (inputProtocol) inputProtocol.disabled = !manual;
        }
        syncSceneApiControls();
        refreshModelDropdown(true);
        if (chatGpt) loadChatGptStatus();
    }

    function loadChatGptStatus() {
        fetchJson('/api/auth/chatgpt/status').then(function (status) {
            btnChatGptLogin.classList.toggle('hidden', status.authorized);
            btnChatGptLogout.classList.toggle('hidden', !status.authorized);
            chatGptStatus.className = 'config-status' + (status.authorized ? ' has-config' : '');
            chatGptStatus.textContent = status.authorized
                ? '已登录 ChatGPT：' + (status.email || '账号已授权')
                : '尚未登录。点击 Continue with ChatGPT 在浏览器中授权。';
            if (status.authorized) loadChatGptModels();
        }).catch(function (err) {
            chatGptStatus.className = 'config-status';
            chatGptStatus.textContent = 'ChatGPT 登录状态读取失败：' + err.message;
        });
    }

    function loadChatGptModels() {
        if (chatGptModelsRequest) return chatGptModelsRequest;
        chatGptModelsState = 'loading';
        chatGptModelsRequest = fetchJson('/api/auth/chatgpt/models').then(function (models) {
            chatGptModels = (models || []).map(function (model) { return model.slug; });
            chatGptModelsState = chatGptModels.length ? 'ready' : 'empty';
        }).catch(function (err) {
            chatGptModelsState = 'error';
            chatGptStatus.textContent += ' · 模型列表读取失败：' + err.message;
        }).finally(function () {
            chatGptModelsRequest = null;
            // 订阅模型独立缓存；迟到的响应不能覆盖中转站列表或用户已输入的模型。
            refreshModelDropdown();
        });
        refreshModelDropdown();
        return chatGptModelsRequest;
    }

    // 场景模型矩阵：静态生效值 + 覆盖输入（留空=清除该字段覆盖，整表提交后端全量替换）
    // 显式清除集合：本行「恢复」点击后，把只有不可见密钥的场景记在这里，
    // 保存时发送 apiKey 空串命中后端“显式清除”语义；填入任何值即撤销清除意图
    let sceneKeyClears = {};
    function renderSceneMatrix(data) {
        if (!data.scenes || data.scenes.length === 0) {
            sceneMatrixDiv.innerHTML = '<p class="empty-hint">后端未返回场景配置（StoryProperties.module 未装配）</p>';
            sceneUnifiedNote.classList.add('hidden');
            return;
        }
        // 场景级 API 开关：null/true=打开（场景可自带地址密钥），false=强制全局
        const apiOn = data.sceneApiEnabled !== false;
        inputSceneApiEnabled.checked = apiOn;
        sceneApiHint.classList.toggle('scene-api-hint-off', !apiOn);
        if (data.unifiedModelEnabled) {
            sceneUnifiedNote.textContent = '分场景路由总开关当前为开启（yml: unified-model-enabled=true）：所有场景统一使用 chat-model，'
                + '此处场景覆盖仍会在统一模型之上生效。';
            sceneUnifiedNote.classList.remove('hidden');
        } else {
            sceneUnifiedNote.classList.add('hidden');
        }
        const header = '<div class="scene-row scene-head-compact">'
            + '<span>场景</span><span>当前生效模型</span><span>参数摘要</span><span>操作</span>'
            + '</div>';
        const rows = data.scenes.map(function (s) {
            // 静态模型统一小写展示：yml 里混有 DeepSeek-V4-Pro / qwen3.8-flash 两种写法，
            // 同一张表里大小写不一致会被误读成"两个不同的模型"；供应商侧模型名不区分大小写，
            // 覆盖输入框同样不收窄写（用户填什么存什么）
            const staticText = s.staticModel ? String(s.staticModel).toLowerCase() : '未配置';
            const staticMeta = [];
            if (s.staticMaxTokens != null) staticMeta.push(String(s.staticMaxTokens) + 'tk');
            if (s.staticTemperature != null) staticMeta.push('t=' + s.staticTemperature);
            if (s.staticEnableThinking != null) staticMeta.push(s.staticEnableThinking ? '思考:开' : '思考:关');
            const badges = (s.independentApi ? '<span class="scene-badge scene-badge-api">独立API</span>' : '')
                + (s.sceneConfigured ? '' : '<span class="scene-badge">回落统一</span>')
                + (s.overridden ? '<span class="scene-badge scene-badge-on">已覆盖</span>' : '');
            const disabledAttr = apiOn ? '' : ' disabled';
            const sceneHint = SCENE_HINTS[s.key] || '';
            return '<div class="scene-row scene-row-expandable" data-scene-key="' + esc(s.key) + '">'
                + '<div class="scene-row-summary">'
                + '<div class="scene-name"><b>' + esc(s.label || s.key) + '</b>'
                + '<span class="scene-key">' + esc(s.key) + '</span>' + badges
                + (sceneHint ? '<span class="scene-hint">' + esc(sceneHint) + '</span>' : '')
                + '</div>'
                + '<div class="scene-summary-effective">'
                + '<span class="scene-summary-model"></span>'
                + '<div class="scene-summary-tags"></div>'
                + '</div>'
                + '<div class="scene-summary-params"></div>'
                + '<div class="scene-row-actions">'
                + '<button type="button" class="btn-secondary scene-toggle-btn" aria-expanded="false">配置 ▾</button>'
                + '</div>'
                + '</div>'
                + '<div class="scene-row-editor hidden">'
                + '<div class="scene-editor-grid">'
                + '<div class="scene-editor-field">'
                + '<span class="scene-editor-label">覆盖 · 模型</span>'
                + '<input type="text" class="scene-input" data-field="model" placeholder="留空 = 跟随全局" autocomplete="off"'
                + (sceneHint ? ' title="' + esc(sceneHint) + '"' : '') + '>'
                + '</div>'
                + '<div class="scene-editor-field">'
                + '<span class="scene-editor-label">中转站</span>'
                + '<select class="scene-input" data-field="providerId"' + disabledAttr + '>'
                + '<option value="">跟随全局</option>'
                + savedProviders.map(function (p) {
                    return '<option value="' + esc(p.id) + '">' + esc(p.name || p.id) + '</option>';
                }).join('')
                + '</select>'
                + '</div>'
                + '<div class="scene-editor-field">'
                + '<span class="scene-editor-label">最大 Tokens</span>'
                + '<input type="number" class="scene-input" data-field="maxTokens" min="1" placeholder="留空回退" autocomplete="off">'
                + '</div>'
                + '<div class="scene-editor-field">'
                + '<span class="scene-editor-label">采样温度</span>'
                + '<input type="number" class="scene-input" data-field="temperature" min="0" max="1" step="0.1" placeholder="留空回退" autocomplete="off">'
                + '</div>'
                + '<div class="scene-editor-field">'
                + '<span class="scene-editor-label">思考开关</span>'
                + '<select class="scene-input" data-field="enableThinking">'
                + '<option value="">默认</option>'
                + '<option value="true">开</option>'
                + '<option value="false">关</option>'
                + '</select>'
                + '</div>'
                + (s.key === 'chapter-content'
                    ? '<div class="scene-editor-field">'
                        + '<label class="scene-static-meta"><span>读取超时（秒）</span>'
                        + '<input type="number" class="scene-input" data-field="readTimeoutSeconds" min="1" max="600" step="1" autocomplete="off">'
                        + '</label></div>'
                    : '')
                + '</div>'
                + '<div class="scene-editor-foot">'
                + '<span class="scene-editor-builtin" title="程序内置默认值，不代表保存后的实际模型或中转站">内置默认：'
                + esc(staticText) + (staticMeta.length ? '（' + esc(staticMeta.join(' · ')) + '）' : '') + '</span>'
                + '<button type="button" class="btn-secondary scene-clear" title="清空本行覆盖输入">恢复默认</button>'
                + '</div>'
                + '</div>'
                + '</div>';
        }).join('');
        sceneMatrixDiv.innerHTML = header + rows;

        function refreshSceneRowSummary(rowEl, s) {
            const modelEl = rowEl.querySelector('.scene-summary-model');
            const tagsEl = rowEl.querySelector('.scene-summary-tags');
            const paramsEl = rowEl.querySelector('.scene-summary-params');
            if (!modelEl || !tagsEl || !paramsEl) return;
            const modelVal = rowEl.querySelector('[data-field="model"]').value.trim();
            const providerVal = rowEl.querySelector('[data-field="providerId"]').value;
            const tokensVal = rowEl.querySelector('[data-field="maxTokens"]').value.trim();
            const tempVal = rowEl.querySelector('[data-field="temperature"]').value.trim();
            const thinkingVal = rowEl.querySelector('[data-field="enableThinking"]').value;
            const readTimeoutEl = rowEl.querySelector('[data-field="readTimeoutSeconds"]');
            const timeoutVal = readTimeoutEl ? readTimeoutEl.value.trim() : '';

            const staticModel = s.staticModel ? String(s.staticModel).toLowerCase() : '未配置';
            const globalModel = inputModel && inputModel.value ? inputModel.value.trim() : '';
            modelEl.textContent = modelVal || (globalModel ? (globalModel + '（跟随全局）') : ('默认 · ' + staticModel));
            modelEl.classList.toggle('is-inherited', !modelVal);

            const tags = [];
            if (modelVal || tokensVal || tempVal || thinkingVal || timeoutVal || providerVal) {
                tags.push('<span class="scene-badge scene-badge-on">已配置</span>');
            } else {
                tags.push('<span class="scene-badge">跟随全局</span>');
            }
            if (providerVal === '__legacy__') {
                tags.push('<span class="scene-badge scene-badge-api">旧版手动地址</span>');
            } else if (providerVal) {
                const p = savedProviders.find(function (x) { return x.id === providerVal; });
                tags.push('<span class="scene-badge scene-badge-api">' + esc((p && p.name) || providerVal) + '</span>');
            }
            tagsEl.innerHTML = tags.join('');

            const parts = [];
            const effTokens = tokensVal || (s.staticMaxTokens != null ? String(s.staticMaxTokens) : '');
            const effTemp = tempVal || (s.staticTemperature != null ? String(s.staticTemperature) : '');
            if (effTokens) parts.push(effTokens + 'tk');
            if (effTemp !== '') parts.push('t=' + effTemp);
            if (thinkingVal === 'true') parts.push('思考:开');
            else if (thinkingVal === 'false') parts.push('思考:关');
            else if (s.staticEnableThinking != null) parts.push(s.staticEnableThinking ? '思考:开' : '思考:关');
            if (timeoutVal) parts.push(timeoutVal + 's');
            paramsEl.textContent = parts.length ? parts.join(' · ') : '沿用默认';
        }

        // 输入值用 property 赋值回填（innerHTML 属性转义不可靠），并绑定行内恢复与展开按钮
        sceneKeyClears = {};
        data.scenes.forEach(function (s) {
            const rowEl = sceneMatrixDiv.querySelector('[data-scene-key="' + cssEscape(s.key) + '"]');
            if (!rowEl) return;
            rowEl.querySelector('[data-field="model"]').value = s.overrideModel || '';
            rowEl.querySelector('[data-field="maxTokens"]').value = s.overrideMaxTokens != null ? s.overrideMaxTokens : '';
            const readTimeout = rowEl.querySelector('[data-field="readTimeoutSeconds"]');
            if (readTimeout) {
                readTimeout.value = s.overrideReadTimeoutSeconds != null ? s.overrideReadTimeoutSeconds : '';
                readTimeout.dataset.inheritPlaceholder = s.staticReadTimeoutSeconds != null
                    ? ('继承 ' + s.staticReadTimeoutSeconds + ' 秒') : '继承网关默认';
            }
            rowEl.querySelector('[data-field="temperature"]').value = s.overrideTemperature != null ? s.overrideTemperature : '';
            rowEl.querySelector('[data-field="enableThinking"]').value =
                s.overrideEnableThinking === true ? 'true' : (s.overrideEnableThinking === false ? 'false' : '');
            // 场景级中转站回显：未覆盖=跟随全局
            const providerSelect = rowEl.querySelector('[data-field="providerId"]');
            providerSelect.value = s.overrideProviderId || '';
            // 历史遗留的「纯手动地址」覆盖（升级前的配置）仍保留提示，避免用户以为配置丢了
            if (!s.overrideProviderId && (s.overrideBaseUrl || s.overrideHasKey)) {
                const legacy = document.createElement('option');
                legacy.value = '__legacy__';
                legacy.textContent = '旧版手动地址（建议改选中转站）';
                providerSelect.appendChild(legacy);
                providerSelect.value = '__legacy__';
            }
            refreshSceneRowSummary(rowEl, s);

            const toggleBtn = rowEl.querySelector('.scene-toggle-btn');
            const editorEl = rowEl.querySelector('.scene-row-editor');
            if (toggleBtn && editorEl) {
                toggleBtn.addEventListener('click', function () {
                    const willOpen = editorEl.classList.contains('hidden');
                    editorEl.classList.toggle('hidden', !willOpen);
                    rowEl.classList.toggle('is-open', willOpen);
                    toggleBtn.setAttribute('aria-expanded', willOpen ? 'true' : 'false');
                    toggleBtn.textContent = willOpen ? '收起 ▴' : '配置 ▾';
                    if (!willOpen) hideModelDropdown();
                });
            }

            rowEl.querySelector('.scene-clear').addEventListener('click', function () {
                rowEl.querySelectorAll('.scene-input').forEach(function (inp) { inp.value = ''; });
                providerSelect.value = '';
                refreshSceneRowSummary(rowEl, s);
                // 该场景只剩一个看不见的密钥覆盖时，下拉本来就是空的——「恢复」此时是
                // 用户移除它的唯一途径：记入显式清除集合，保存时发 apiKey 空串让后端删掉
                if (s.overrideHasKey && s.key) {
                    sceneKeyClears[s.key] = true;
                    showToast('场景「' + (s.label || s.key) + '」的旧版密钥覆盖将在保存时清除');
                }
            });
            // 用户又动了本行任何一个输入 = 撤销「恢复」的清除意图，按正常编辑提交
            rowEl.querySelectorAll('.scene-input').forEach(function (inp) {
                inp.addEventListener('input', function () {
                    delete sceneKeyClears[s.key];
                    refreshSceneRowSummary(rowEl, s);
                });
                inp.addEventListener('change', function () {
                    delete sceneKeyClears[s.key];
                    refreshSceneRowSummary(rowEl, s);
                });
            });
            // 本行换站：该行的模型框下拉要跟着换成新站的模型（行内站优先于全局站）
            providerSelect.addEventListener('change', function () {
                refreshSceneRowSummary(rowEl, s);
                refreshModelDropdown(true);
                if (inputSceneApiEnabled.checked && providerSelect.value && providerSelect.value !== '__legacy__') {
                    ensureProviderModels(providerSelect.value);
                }
            });
        });
        syncSceneApiControls();
    }

    /** 只切换控件可用状态，开关保存不能重建场景矩阵、丢掉未保存的覆盖 */
    function syncSceneApiControls() {
        const apiOn = inputSceneApiEnabled.checked;
        const chatGpt = inputAuthMode.value === 'chatgpt';
        sceneApiHint.classList.toggle('scene-api-hint-off', !apiOn || chatGpt);
        sceneMatrixDiv.querySelectorAll('[data-field="providerId"]').forEach(function (select) {
            select.disabled = !apiOn || chatGpt;
        });
        const readTimeout = sceneMatrixDiv.querySelector('[data-field="readTimeoutSeconds"]');
        if (readTimeout) {
            readTimeout.disabled = chatGpt;
            readTimeout.previousElementSibling.textContent = chatGpt ? '读取超时：OAuth 不适用' : '读取超时（秒）';
            readTimeout.placeholder = chatGpt ? 'OAuth 不适用' : readTimeout.dataset.inheritPlaceholder;
            readTimeout.title = chatGpt ? 'OAuth 不适用；切回普通 API 后沿用已保存的设置'
                : '1–600 秒，留空' + readTimeout.dataset.inheritPlaceholder;
        }
    }

    // 场景级 API 开关勾选即保存，但仅更新开关，不回填其他配置草稿。
    inputSceneApiEnabled.addEventListener('change', function () {
        const wanted = inputSceneApiEnabled.checked;
        inputSceneApiEnabled.disabled = true;
        syncSceneApiControls();
        refreshModelDropdown(true);
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ sceneApiEnabled: wanted })
        })
        .then(function () {
            sceneStatus(wanted
                ? '场景级 API 已开启：各场景可选中转站，模型列表优先使用该行所选站'
                : '场景级 API 已关闭：所有场景强制走全局中转站，场景选站不生效', 'ok');
            showToast(wanted ? '场景级 API 已开启' : '场景级 API 已关闭（统一走全局）');
        })
        .catch(function (err) {
            inputSceneApiEnabled.checked = !wanted;
            syncSceneApiControls();
            refreshModelDropdown(true);
            sceneStatus('场景级 API 开关保存失败：' + err.message, 'error');
            showToast('开关保存失败：' + err.message);
        })
        .finally(function () { inputSceneApiEnabled.disabled = false; });
    });

    function cssEscape(s) {
        if (window.CSS && CSS.escape) return CSS.escape(s);
        return String(s).replace(/([^a-zA-Z0-9_\u00A0-\uFFFF-])/g, '\\$1');
    }

    function sceneStatus(msg, type) {
        sceneStatusDiv.textContent = msg;
        sceneStatusDiv.classList.remove('hidden');
        sceneStatusDiv.classList.toggle('has-config', type === 'ok' || type === 'error');
        sceneStatusDiv.style.borderColor = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
        sceneStatusDiv.style.color = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
    }

    function saveSceneOverrides() {
        const readTimeoutInput = sceneMatrixDiv.querySelector('[data-field="readTimeoutSeconds"]');
        const readTimeoutSeconds = readTimeoutInput && readTimeoutInput.value !== ''
            ? readTimeoutInput.valueAsNumber : null;
        if (readTimeoutInput && (readTimeoutInput.validity.badInput || (readTimeoutSeconds != null
                && (!Number.isInteger(readTimeoutSeconds) || readTimeoutSeconds < 1 || readTimeoutSeconds > 600)))) {
            sceneStatus('正文读取超时须为 1–600 的整数秒，留空则继承。', 'error');
            return;
        }
        const scenes = {};
        sceneMatrixDiv.querySelectorAll('.scene-row[data-scene-key]').forEach(function (rowEl) {
            const key = rowEl.getAttribute('data-scene-key');
            const rowTimeout = key === 'chapter-content' ? readTimeoutSeconds : null;
            const model = rowEl.querySelector('[data-field="model"]').value.trim();
            const maxTokens = rowEl.querySelector('[data-field="maxTokens"]').value.trim();
            const temperature = rowEl.querySelector('[data-field="temperature"]').value.trim();
            const thinkingRaw = rowEl.querySelector('[data-field="enableThinking"]').value;
            // 中转站：空=跟随全局；__legacy__=保留旧版手动地址覆盖（不提交该字段，后端原样保留）
            const providerRaw = rowEl.querySelector('[data-field="providerId"]').value;
            const providerId = providerRaw === '__legacy__' ? null : providerRaw;
            if (!model && !maxTokens && !temperature && !thinkingRaw && !providerId && rowTimeout == null) {
                // 正文只清超时时显式提交空行，保留不可见的旧地址/密钥。不提交实际凭据。
                if (sceneKeyClears[key]) scenes[key] = { apiKey: '' };
                else if (key === 'chapter-content' && providerRaw === '__legacy__') scenes[key] = {};
                return;
            }
            const entry = {};
            if (model) entry.model = model;
            if (maxTokens) entry.maxTokens = parseInt(maxTokens, 10);
            if (rowTimeout != null) entry.readTimeoutSeconds = rowTimeout;
            if (temperature !== '') entry.temperature = parseFloat(temperature);
            if (thinkingRaw === 'true' || thinkingRaw === 'false') {
                entry.enableThinking = (thinkingRaw === 'true');
            }
            if (providerId) entry.providerId = providerId;
            scenes[key] = entry;
        });
        btnSaveSceneConfig.disabled = true;
        // 开关状态一并提交（null/true=打开，false=强制全局）
        const body = { scenes: scenes, sceneApiEnabled: inputSceneApiEnabled.checked };
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        })
        .then(function (data) {
            renderLlmConfig(data);
            const count = Object.keys(scenes).length;
            sceneStatus('场景覆盖已保存：' + count + ' 个场景生效覆盖，其余回退下层配置；场景级选站='
                + (inputSceneApiEnabled.checked ? '开' : '关（全部走全局地址密钥）'), 'ok');
            showToast('场景模型覆盖已保存并生效');
        })
        .catch(function (err) {
            sceneStatus('场景覆盖保存失败：' + err.message, 'error');
            showToast('场景覆盖保存失败：' + err.message);
        })
        .finally(function () { btnSaveSceneConfig.disabled = false; });
    }

    function resetSceneOverrides() {
        btnResetSceneConfig.disabled = true;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ resetScenes: true })
        })
        .then(function (data) {
            renderLlmConfig(data);
            sceneStatus('场景覆盖已全部清除，全部场景回退全局覆盖 / yml 静态配置', 'ok');
            showToast('场景覆盖已清除');
        })
        .catch(function (err) {
            sceneStatus('场景覆盖清除失败：' + err.message, 'error');
            showToast('清除失败：' + err.message);
        })
        .finally(function () { btnResetSceneConfig.disabled = false; });
    }

    // ===== 全局兜底模型（所有场景共用一份）=====
    const inputFallbackModel = document.getElementById('fallback_model');
    const inputFallbackMaxTokens = document.getElementById('fallback_maxTokens');
    const inputFallbackTemperature = document.getElementById('fallback_temperature');
    const inputFallbackBaseUrl = document.getElementById('fallback_baseUrl');
    const inputFallbackApiKey = document.getElementById('fallback_apiKey');
    const inputFallbackProvider = document.getElementById('fallback_provider');
    const inputFallbackManualToggle = document.getElementById('fallback_manual_toggle');
    const fallbackManualPanel = document.getElementById('fallback-manual-panel');
    const btnSaveFallback = document.getElementById('btn-save-fallback');
    const btnResetFallback = document.getElementById('btn-reset-fallback');
    const fallbackStatusDiv = document.getElementById('fallback-status');

    function fallbackStatus(msg, type) {
        if (!fallbackStatusDiv) return;
        fallbackStatusDiv.textContent = msg;
        fallbackStatusDiv.classList.remove('hidden');
        fallbackStatusDiv.classList.toggle('has-config', type === 'ok' || type === 'error');
        fallbackStatusDiv.style.borderColor = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
        fallbackStatusDiv.style.color = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
    }

    /**
     * 回填兜底模型：生效值优先展示覆盖值，未覆盖时显示 yml 静态值。
     * 密钥永不回显——只给"已配置"的占位提示，留空提交=保留现有。
     */
    function renderFallback(data) {
        if (!inputFallbackModel) return;
        // 中转站下拉：跟随主模型 + 各站（与场景矩阵同款）
        inputFallbackProvider.innerHTML = '<option value="">跟随主模型</option>'
            + savedProviders.map(function (p) {
                const tag = p.protocol && p.protocol !== 'openai' ? ' [' + esc(p.protocol) + ']' : '';
                return '<option value="' + esc(p.id) + '">' + esc(p.name || p.id) + tag + '</option>';
            }).join('');
        const fb = data && data.fallback ? data.fallback : null;
        if (!fb) {
            inputFallbackModel.value = '';
            inputFallbackMaxTokens.value = '';
            inputFallbackTemperature.value = '';
            inputFallbackBaseUrl.value = '';
            inputFallbackApiKey.value = '';
            inputFallbackProvider.value = '';
            inputFallbackManualToggle.checked = false;
            syncFallbackManualMode();
            return;
        }
        inputFallbackModel.value = fb.overrideModel || fb.staticModel || '';
        // 上限/温度只回显覆盖值：回显静态值会让"留空=沿用"的承诺失真
        // （用户不动它保存，静态值就落成了覆盖；之后改 yml 静态值也不会生效）
        inputFallbackMaxTokens.value = fb.overrideMaxTokens != null ? fb.overrideMaxTokens : '';
        inputFallbackMaxTokens.placeholder = fb.staticMaxTokens != null
            ? ('静态默认 ' + fb.staticMaxTokens + '，留空沿用主模型') : '留空沿用主模型';
        inputFallbackTemperature.value = fb.overrideTemperature != null ? fb.overrideTemperature : '';
        inputFallbackProvider.value = fb.overrideProviderId || '';
        // 手动模式判定：没选中转站却存着手动地址/密钥（升级前老配置或主动填的）→ 自动展开
        inputFallbackManualToggle.checked = !fb.overrideProviderId
            && (!!fb.overrideBaseUrl || !!fb.overrideHasKey);
        syncFallbackManualMode();
        inputFallbackBaseUrl.value = fb.overrideBaseUrl || fb.staticBaseUrl || '';
        inputFallbackApiKey.value = '';
        // 密钥不回显：已覆盖时给掩码提示，留空提交 = 保留现有密钥
        const hasKey = fb.overrideHasKey || fb.staticHasKey;
        const masked = fb.overrideApiKeyMasked || fb.staticApiKeyMasked || '已掩码';
        inputFallbackApiKey.placeholder = hasKey
            ? ('已配置（' + masked + '），留空保留')
            : '留空沿用主模型';
        inputFallbackModel.placeholder = fb.effectiveModel
            ? ('当前生效：' + fb.effectiveModel)
            : '留空 = 不启用兜底';
    }

    /** 兜底手动模式：与全局同款二选一（手动地址 vs 中转站） */
    function syncFallbackManualMode() {
        const manual = inputFallbackManualToggle.checked;
        fallbackManualPanel.classList.toggle('hidden', !manual);
        inputFallbackProvider.disabled = manual;
        inputFallbackBaseUrl.disabled = !manual;
        inputFallbackApiKey.disabled = !manual;
        if (manual) inputFallbackProvider.value = '';
        return manual;
    }

    /** 用户主动切回跟随/中转站模式时清掉手动地址（渲染回显时不调用） */
    function clearFallbackManualFieldsOnLeavingManualMode() {
        if (!inputFallbackManualToggle.checked) {
            inputFallbackBaseUrl.value = '';
            inputFallbackApiKey.value = '';
        }
    }

    function saveFallback() {
        const model = inputFallbackModel.value.trim();
        const maxTokens = inputFallbackMaxTokens.value.trim();
        const temperature = inputFallbackTemperature.value.trim();
        const manual = inputFallbackManualToggle.checked;
        const providerId = manual ? '' : inputFallbackProvider.value;
        const baseUrl = manual ? inputFallbackBaseUrl.value.trim() : '';
        const apiKey = manual ? inputFallbackApiKey.value.trim() : '';
        // 与场景矩阵同款：整表留空 = 清除兜底覆盖（回退 yml 静态值）
        if (!model && !maxTokens && !temperature && !providerId && !baseUrl && !apiKey) {
            resetFallback();
            return;
        }
        const entry = {};
        if (model) entry.model = model;
        if (maxTokens) entry.maxTokens = parseInt(maxTokens, 10);
        if (temperature !== '') entry.temperature = parseFloat(temperature);
        // 中转站模式下只发站引用（地址密钥协议由站提供）；手动模式才发地址密钥
        if (providerId) entry.providerId = providerId;
        if (baseUrl) entry.baseUrl = baseUrl;
        if (apiKey) entry.apiKey = apiKey;

        btnSaveFallback.disabled = true;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ fallback: entry })
        })
        .then(function (data) {
            renderLlmConfig(data);
            fallbackStatus('兜底模型已保存并生效：' + (model || '沿用静态配置')
                + (providerId ? '（中转站 ' + providerId + '）' : ''), 'ok');
            showToast('兜底模型已保存');
        })
        .catch(function (err) {
            fallbackStatus('兜底模型保存失败：' + err.message, 'error');
            showToast('保存失败：' + err.message);
        })
        .finally(function () { btnSaveFallback.disabled = false; });
    }

    function resetFallback() {
        btnResetFallback.disabled = true;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ resetFallback: true })
        })
        .then(function (data) {
            renderLlmConfig(data);
            fallbackStatus('兜底模型覆盖已清除，回退到程序内置配置', 'ok');
            showToast('兜底覆盖已清除');
        })
        .catch(function (err) {
            fallbackStatus('兜底覆盖清除失败：' + err.message, 'error');
            showToast('清除失败：' + err.message);
        })
        .finally(function () { btnResetFallback.disabled = false; });
    }

    if (btnSaveFallback) btnSaveFallback.addEventListener('click', saveFallback);
    if (btnResetFallback) btnResetFallback.addEventListener('click', resetFallback);
    if (inputFallbackProvider) inputFallbackProvider.addEventListener('change', function () {
        refreshModelDropdown(true);
        if (inputFallbackProvider.value) ensureProviderModels(inputFallbackProvider.value);
    });
    if (inputFallbackManualToggle) inputFallbackManualToggle.addEventListener('change', function () {
        const manual = syncFallbackManualMode();
        if (!manual) clearFallbackManualFieldsOnLeavingManualMode();
        refreshModelDropdown(true);
        fallbackStatus(manual
            ? '手动模式：直接填地址与密钥（保存后不使用中转站）'
            : '已切回跟随模式：地址密钥由主模型或选中的中转站提供', 'ok');
    });

    function loadLlmConfig() {
        fetchJson('/api/config/llm')
        .then(renderLlmConfig)
        .catch(function (err) {
            llmStatusDiv.className = 'config-status';
            llmStatusDiv.textContent = '配置读取失败：' + err.message;
            sceneMatrixDiv.innerHTML = '<p class="empty-hint">配置读取失败：' + esc(err.message) + '</p>';
        });
    }

    llmConfigForm.addEventListener('submit', function (e) {
        e.preventDefault();
        const body = { reset: false, authMode: inputAuthMode.value };
        const manual = inputManualToggle.checked;
        // 手动模式才提交地址密钥与协议；中转站模式提交站引用即可（站里已有地址密钥协议），
        // 两套都发会让后端存的配置与界面所见不一致
        if (manual) {
            if (inputBaseUrl.value.trim() !== '') body.baseUrl = inputBaseUrl.value.trim();
            if (inputApiKey.value.trim() !== '') body.apiKey = inputApiKey.value.trim();
            if (inputProtocol) body.protocol = inputProtocol.value;
        }
        if (inputModel.value.trim() !== '') body.model = inputModel.value.trim();
        if (inputMaxTokens.value.trim() !== '') body.maxTokens = parseInt(inputMaxTokens.value, 10);
        // 中转站引用随全局表单提交：'' = 手动模式（清除引用），选中 id = 地址密钥协议走该站
        body.providerId = manual ? '' : inputProvider.value;
        btnSaveLlmConfig.disabled = true;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        })
        .then(function (data) {
            renderLlmConfig(data);
            showToast('模型接入配置已保存并生效');
        })
        .catch(function (err) {
            llmStatusDiv.className = 'config-status';
            llmStatusDiv.textContent = '配置保存失败：' + err.message;
            showToast('配置保存失败：' + err.message);
        })
        .finally(function () { btnSaveLlmConfig.disabled = false; });
    });

    inputAuthMode.addEventListener('change', renderAuthMode);

    btnChatGptLogin.addEventListener('click', function () {
        const popup = window.open('', 'novel-factory-chatgpt-login', 'width=720,height=760');
        btnChatGptLogin.disabled = true;
        fetchJson('/api/auth/chatgpt/start', { method: 'POST' })
        .then(function (result) {
            if (!popup) throw new Error('浏览器阻止了登录窗口，请允许本站弹窗');
            popup.location.href = result.url;
            popup.focus();
        })
        .catch(function (err) {
            if (popup) popup.close();
            showToast('ChatGPT 登录启动失败：' + err.message);
        })
        .finally(function () { btnChatGptLogin.disabled = false; });
    });

    btnChatGptLogout.addEventListener('click', function () {
        btnChatGptLogout.disabled = true;
        fetchJson('/api/auth/chatgpt', { method: 'DELETE' })
        .then(function () {
            loadChatGptStatus();
            showToast('已退出 ChatGPT 登录');
        })
        .catch(function (err) { showToast('退出失败：' + err.message); })
        .finally(function () { btnChatGptLogout.disabled = false; });
    });

    window.addEventListener('message', function (event) {
        if (!event.data || event.data.type !== 'chatgpt-auth-complete') return;
        if (event.data.success) {
            inputAuthMode.value = 'chatgpt';
            renderAuthMode();
            showToast('ChatGPT 登录成功，请确认模型并保存配置');
        } else {
            loadChatGptStatus();
        }
    });

    btnResetLlmConfig.addEventListener('click', function () {
        btnResetLlmConfig.disabled = true;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ reset: true })
        })
        .then(function (data) {
            renderLlmConfig(data);
            showToast('运行时覆盖已清除（含场景覆盖与中转站引用），回退 yml 静态配置');
        })
        .catch(function (err) {
            llmStatusDiv.className = 'config-status';
            llmStatusDiv.textContent = '清除失败：' + err.message;
            showToast('清除失败：' + err.message);
        })
        .finally(function () { btnResetLlmConfig.disabled = false; });
    });

    btnSaveSceneConfig.addEventListener('click', saveSceneOverrides);
    btnResetSceneConfig.addEventListener('click', resetSceneOverrides);

    // ===== 我的参考资料（data/references：与内置 58 份同待遇，进索引被检索）=====
    const userReferenceListDiv = document.getElementById('user-reference-list');
    const referenceEditorDiv = document.getElementById('reference-editor');
    const inputReferenceName = document.getElementById('reference_file_name');
    const referenceContentEl = document.getElementById('reference_content');
    const btnNewReference = document.getElementById('btn-new-reference');
    const btnSaveReference = document.getElementById('btn-save-reference');
    const btnCancelReference = document.getElementById('btn-cancel-reference');
    const userReferenceStatusDiv = document.getElementById('user-reference-status');
    const inputImportPath = document.getElementById('reference_import_path');
    const inputImportName = document.getElementById('reference_import_name');
    const btnImportReference = document.getElementById('btn-import-reference');
    let referenceEditorVersion = 0;

    function referenceStatus(msg, type) {
        userReferenceStatusDiv.textContent = msg;
        userReferenceStatusDiv.classList.remove('hidden');
        userReferenceStatusDiv.classList.toggle('has-config', type === 'ok' || type === 'error');
        userReferenceStatusDiv.style.borderColor = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
        userReferenceStatusDiv.style.color = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
    }

    const REFERENCE_GROUP_LABELS = {
        technique: '写作技法（正文/审校检索）',
        structure: '结构模板（计划/蓝图检索）',
        genre: '题材设定（设定集/蓝图检索）'
    };

    function loadUserReferences() {
        fetchJson('/api/assets/references')
        .then(function (list) {
            if (!list || !list.length) {
                userReferenceListDiv.innerHTML = '<p class="empty-hint">还没有自备资料。点「新增资料」，把你的范例或题材知识喂给产线。</p>';
                return;
            }
            userReferenceListDiv.innerHTML = list.map(function (r) {
                const meta = [];
                if (r.group && REFERENCE_GROUP_LABELS[r.group]) meta.push(REFERENCE_GROUP_LABELS[r.group]);
                meta.push(Math.round(r.sizeBytes / 1024) + ' KB');
                return '<div class="scene-row asset-row-reference" data-reference="' + esc(r.fileName) + '">'
                    + '<div class="scene-name"><b>' + esc(r.title || r.fileName) + '</b>'
                    + '<span class="scene-key">' + esc(r.fileName) + '</span></div>'
                    + '<div class="scene-static"><span>' + esc(r.digest || '') + '</span>'
                    + '<span class="scene-static-meta">' + esc(meta.join(' · ')) + '</span></div>'
                    + '<button type="button" class="btn-secondary scene-clear" data-act="edit">编辑</button>'
                    + '<button type="button" class="btn-secondary scene-clear" data-act="delete">删除</button>'
                    + '</div>';
            }).join('');
            userReferenceListDiv.querySelectorAll('[data-act]').forEach(function (btn) {
                btn.addEventListener('click', function () {
                    const name = btn.closest('[data-reference]').getAttribute('data-reference');
                    if (btn.getAttribute('data-act') === 'edit') openReferenceEditor(name);
                    else deleteReference(name);
                });
            });
        })
        .catch(function (err) {
            userReferenceListDiv.innerHTML = '<p class="empty-hint">资料列表读取失败：' + esc(err.message) + '</p>';
        });
    }

    function closeReferenceEditor() {
        referenceEditorVersion++;
        referenceEditorDiv.classList.add('hidden');
    }

    function openReferenceEditor(fileName) {
        const version = ++referenceEditorVersion;
        referenceEditorDiv.classList.remove('hidden');
        inputReferenceName.value = fileName || '';
        inputReferenceName.disabled = Boolean(fileName);
        referenceContentEl.value = '';
        referenceContentEl.disabled = Boolean(fileName);
        btnSaveReference.disabled = Boolean(fileName);
        if (fileName) {
            fetchJson('/api/assets/references/' + encodeURIComponent(fileName))
            .then(function (body) {
                if (version !== referenceEditorVersion) return;
                referenceContentEl.value = body.content || '';
                referenceContentEl.disabled = false;
                btnSaveReference.disabled = false;
            })
            .catch(function (err) {
                if (version === referenceEditorVersion) referenceStatus('读取失败：' + err.message, 'error');
            });
        }
        referenceEditorDiv.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    }

    function saveReference() {
        if (btnSaveReference.disabled) return;
        const version = referenceEditorVersion;
        const name = inputReferenceName.value.trim();
        if (!name) { referenceStatus('资料名不能为空（小写字母/数字/连字符）', 'error'); return; }
        const content = referenceContentEl.value;
        if (!content.trim()) { referenceStatus('内容不能为空', 'error'); return; }
        btnSaveReference.disabled = true;
        fetchJson('/api/assets/references/' + encodeURIComponent(name), {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ content: content })
        })
        .then(function () {
            loadUserReferences();
            if (version !== referenceEditorVersion) return;
            referenceStatus('资料「' + name + '」已保存，下一批作业生效（检索/向量索引自动纳入）', 'ok');
            showToast('参考资料已保存');
            closeReferenceEditor();
        })
        .catch(function (err) {
            if (version !== referenceEditorVersion) return;
            referenceStatus('保存失败：' + err.message, 'error');
            btnSaveReference.disabled = false;
        });
    }

    function deleteReference(name) {
        if (!window.confirm('删除资料「' + name + '」？它将不再被检索注入。')) return;
        fetchJson('/api/assets/references/' + encodeURIComponent(name), { method: 'DELETE' })
        .then(function () {
            referenceStatus('资料「' + name + '」已删除', 'ok');
            showToast('参考资料已删除');
            loadUserReferences();
        })
        .catch(function (err) { referenceStatus('删除失败：' + err.message, 'error'); });
    }

    if (btnNewReference) btnNewReference.addEventListener('click', function () { openReferenceEditor(null); });
    if (btnSaveReference) btnSaveReference.addEventListener('click', saveReference);
    if (btnCancelReference) btnCancelReference.addEventListener('click', closeReferenceEditor);

    /** 从文件路径推资料名：去扩展名 → 小写 → 非法字符压成连字符 → 去首尾连字符 */
    function referenceNameFromPath(path) {
        const base = String(path).split(/[\\/]/).pop() || '';
        const stem = base.replace(/\.[^.]*$/, '');
        const slug = stem.toLowerCase().replace(/[^a-z0-9-]+/g, '-').replace(/^-+|-+$/g, '');
        return slug;
    }

    /** 从本地文件导入资料：后端读全文复制进 data/references，源文件之后移动/删除不受影响 */
    function importReference() {
        const path = inputImportPath.value.trim();
        if (!path) { referenceStatus('先填本地文件路径（md / txt）', 'error'); return; }
        let name = inputImportName.value.trim() || referenceNameFromPath(path);
        if (!name) {
            referenceStatus('文件名无法转成合法资料名（需含字母或数字），请在「资料名」里手动填写', 'error');
            return;
        }
        btnImportReference.disabled = true;
        fetchJson('/api/assets/references/' + encodeURIComponent(name) + '/import', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ sourcePath: path })
        })
        .then(function (list) {
            const title = (list || []).filter(function (r) { return r.fileName === name; })[0];
            referenceStatus('已导入「' + (title ? title.title : name) + '」（' + name
                + '），下一批作业生效（检索/向量索引自动纳入）', 'ok');
            showToast('资料已导入');
            inputImportPath.value = '';
            inputImportName.value = '';
            loadUserReferences();
        })
        .catch(function (err) { referenceStatus('导入失败：' + err.message, 'error'); })
        .finally(function () { btnImportReference.disabled = false; });
    }

    if (btnImportReference) btnImportReference.addEventListener('click', importReference);
    if (inputImportPath) inputImportPath.addEventListener('change', function () {
        // 填了路径且没手动指定资料名时，实时预览自动生成的名字
        if (!inputImportName.value.trim()) {
            const slug = referenceNameFromPath(inputImportPath.value);
            inputImportName.placeholder = slug || '文件名无法自动生成，请手动填写';
        }
    });

    // ===== 文风（data/styles 覆盖内置 styles/{genre}.md）=====
    const styleListDiv = document.getElementById('style-list');
    const styleEditorDiv = document.getElementById('style-editor');
    const styleEditorTitle = document.getElementById('style_editor_title');
    const styleContentEl = document.getElementById('style_content');
    const btnSaveStyle = document.getElementById('btn-save-style');
    const btnResetStyle = document.getElementById('btn-reset-style');
    const btnCancelStyle = document.getElementById('btn-cancel-style');
    const styleStatusDiv = document.getElementById('style-status');
    /** 编辑态覆盖标记：恢复内置按钮只在已有覆盖时可用 */
    let styleEditorVersion = 0;

    const GENRE_LABELS = {
        fantasy: '玄幻 / 修仙', magic: '架空奇幻 / 魔法', ability: '都市异能', suspense: '悬疑 / 推理 / 刑侦',
        romance: '言情 / 情感', scifi: '科幻 / 星际', apocalypse: '末世 / 废土',
        'infinite-flow': '无限流 / 副本', urban: '都市现实 / 重生 / 年代', wuxia: '武侠 / 江湖',
        history: '历史 / 权谋', war: '军事 / 战争群像', gaming: '游戏 / 电竞', sports: '体育竞技',
        'farm-food': '种田 / 美食经营', school: '校园 / 成长', 'performing-arts': '演艺 / 直播',
        workplace: '职业 / 职场', adventure: '探险 / 远行', default: '通用（未命中题材时）'
    };

    function styleStatus(msg, type) {
        styleStatusDiv.textContent = msg;
        styleStatusDiv.classList.remove('hidden');
        styleStatusDiv.classList.toggle('has-config', type === 'ok' || type === 'error');
        styleStatusDiv.style.borderColor = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
        styleStatusDiv.style.color = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
    }

    function loadStyles() {
        fetchJson('/api/assets/styles')
        .then(function (list) {
            styleListDiv.innerHTML = list.map(function (s) {
                const label = GENRE_LABELS[s.code] || s.code;
                let badge;
                if (s.hasOverride) badge = '<span class="scene-badge scene-badge-on">自定义生效中</span>';
                else if (s.hasBuiltin) badge = '<span class="scene-badge">内置</span>';
                else badge = '<span class="scene-badge">无专属（回落通用）</span>';
                return '<div class="scene-row asset-row-style" data-style="' + esc(s.code) + '">'
                    + '<div class="scene-name"><b>' + esc(label) + '</b>'
                    + '<span class="scene-key">' + esc(s.code) + '</span>' + badge + '</div>'
                    + '<button type="button" class="btn-secondary scene-clear" data-act="edit">编辑</button>'
                    + '</div>';
            }).join('');
            styleListDiv.querySelectorAll('[data-act]').forEach(function (btn) {
                btn.addEventListener('click', function () {
                    openStyleEditor(btn.closest('[data-style]').getAttribute('data-style'));
                });
            });
        })
        .catch(function (err) {
            styleListDiv.innerHTML = '<p class="empty-hint">文风列表读取失败：' + esc(err.message) + '</p>';
        });
    }

    function closeStyleEditor() {
        styleEditorVersion++;
        styleEditorDiv.classList.add('hidden');
    }

    function openStyleEditor(code) {
        const version = ++styleEditorVersion;
        styleEditorDiv.classList.remove('hidden');
        styleEditorDiv.setAttribute('data-editing-code', code);
        styleEditorTitle.value = (GENRE_LABELS[code] || code) + '（' + code + '）';
        styleContentEl.value = '';
        styleContentEl.placeholder = '';
        styleContentEl.disabled = true;
        btnSaveStyle.disabled = true;
        btnResetStyle.disabled = true;
        btnResetStyle.classList.add('hidden');
        fetchJson('/api/assets/styles/' + encodeURIComponent(code))
        .then(function (body) {
            if (version !== styleEditorVersion) return;
            styleContentEl.value = body.content || '';
            styleContentEl.disabled = false;
            btnSaveStyle.disabled = false;
            btnResetStyle.classList.toggle('hidden', !body.overridden && !body.builtin);
            btnResetStyle.disabled = !body.overridden;
            if (!body.builtin && !body.overridden) {
                styleContentEl.placeholder = '该题材还没有专属文风。写一篇，保存后即拥有专属文风（不再回落通用版）。';
            }
        })
        .catch(function (err) {
            if (version === styleEditorVersion) styleStatus('读取失败：' + err.message, 'error');
        });
        styleEditorDiv.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    }

    function writeStyle(target, options, successMessage, successToast) {
        const version = styleEditorVersion;
        const resetDisabled = btnResetStyle.disabled;
        btnSaveStyle.disabled = true;
        btnResetStyle.disabled = true;
        fetchJson('/api/assets/styles/' + encodeURIComponent(target), options)
        .then(function () {
            loadStyles();
            if (version !== styleEditorVersion) return;
            styleStatus(successMessage, 'ok');
            showToast(successToast);
            closeStyleEditor();
        })
        .catch(function (err) {
            if (version !== styleEditorVersion) return;
            styleStatus((options.method === 'PUT' ? '保存失败：' : '恢复失败：') + err.message, 'error');
            btnSaveStyle.disabled = false;
            btnResetStyle.disabled = resetDisabled;
        });
    }

    if (btnSaveStyle) btnSaveStyle.addEventListener('click', function () {
        if (btnSaveStyle.disabled) return;
        const target = styleEditorDiv.getAttribute('data-editing-code');
        if (!target) { styleStatus('请先从列表选择要编辑的题材', 'error'); return; }
        const content = styleContentEl.value;
        if (!content.trim()) { styleStatus('文风内容不能为空', 'error'); return; }
        writeStyle(target, {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ content: content })
        }, '「' + target + '」文风已保存，下次生成即用新版', '文风已保存');
    });

    if (btnResetStyle) btnResetStyle.addEventListener('click', function () {
        if (btnResetStyle.disabled) return;
        const target = styleEditorDiv.getAttribute('data-editing-code');
        if (!target) return;
        if (!window.confirm('恢复「' + target + '」的内置文风？你的自定义版本将被删除。')) return;
        writeStyle(target, { method: 'DELETE' }, '已恢复内置文风（' + target + '）', '已恢复内置文风');
    });

    if (btnCancelStyle) btnCancelStyle.addEventListener('click', closeStyleEditor);

    function loadUserAssets() {
        loadUserReferences();
        loadStyles();
    }

    // ===== 向量检索分区（可运行时覆盖：地址/密钥/模型/维度；客户端按调用重建，保存即生效） =====
    const embedForm = document.getElementById('embed-form');
    const embedStatusDiv = document.getElementById('embed-status');
    const inputEmbedBaseUrl = document.getElementById('embed_baseUrl');
    const inputEmbedApiKey = document.getElementById('embed_apiKey');
    const inputEmbedModel = document.getElementById('embed_model');
    const inputEmbedDimensions = document.getElementById('embed_dimensions');
    const btnSaveEmbed = document.getElementById('btn-save-embed');
    const btnResetEmbed = document.getElementById('btn-reset-embed');

    function renderEmbedding(emb) {
        if (!embedForm) return;
        const fields = [inputEmbedBaseUrl, inputEmbedApiKey, inputEmbedModel, inputEmbedDimensions, btnSaveEmbed, btnResetEmbed];
        if (!emb || !emb.configured) {
            fields.forEach(function (el) { if (el) el.disabled = true; });
            embedStatusDiv.className = 'config-status';
            embedStatusDiv.classList.remove('hidden');
            embedStatusDiv.textContent = 'yml 未配置 module.embedding-api 静态段：先在 yml 里配好，再谈运行时覆盖';
            return;
        }
        fields.forEach(function (el) { if (el) el.disabled = false; });
        inputEmbedBaseUrl.value = emb.overrideBaseUrl || '';
        inputEmbedApiKey.value = '';
        inputEmbedModel.value = emb.overrideModel || '';
        inputEmbedDimensions.value = emb.overrideDimensions != null ? emb.overrideDimensions : '';
        inputEmbedBaseUrl.placeholder = '留空沿用静态：' + (emb.baseUrl || '未配置');
        inputEmbedModel.placeholder = '留空沿用静态：' + (emb.model || '未配置');
        inputEmbedDimensions.placeholder = emb.dimensions != null ? '留空沿用静态：' + emb.dimensions : '留空走供应商默认';
        embedStatusDiv.textContent = '静态生效：模型=' + (emb.model || '未配置')
            + ' · 维度=' + (emb.dimensions != null ? emb.dimensions : '供应商默认')
            + ' · Key ' + (emb.hasKey ? '已配置（' + (emb.apiKeyMasked || '已掩码') + '）' : '未配置')
            + (emb.overridden ? '；嵌入覆盖生效中（保存后下次向量调用即用新值）' : '；当前无嵌入覆盖');
        embedStatusDiv.classList.remove('hidden');
        embedStatusDiv.classList.toggle('has-config', emb.overridden === true);
    }

    function embedStatus(msg, type) {
        embedStatusDiv.textContent = msg;
        embedStatusDiv.classList.remove('hidden');
        embedStatusDiv.classList.toggle('has-config', type === 'ok' || type === 'error');
        embedStatusDiv.style.borderColor = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
        embedStatusDiv.style.color = type === 'error' ? 'var(--error)' : (type === 'ok' ? 'var(--ok)' : '');
    }

    embedForm.addEventListener('submit', function (e) {
        e.preventDefault();
        const embedding = {};
        if (inputEmbedBaseUrl.value.trim() !== '') embedding.baseUrl = inputEmbedBaseUrl.value.trim();
        if (inputEmbedApiKey.value.trim() !== '') embedding.apiKey = inputEmbedApiKey.value.trim();
        if (inputEmbedModel.value.trim() !== '') embedding.model = inputEmbedModel.value.trim();
        if (inputEmbedDimensions.value.trim() !== '') embedding.dimensions = parseInt(inputEmbedDimensions.value, 10);
        btnSaveEmbed.disabled = true;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ embedding: embedding })
        })
        .then(function (data) {
            renderLlmConfig(data);
            showToast('嵌入覆盖已保存，下次向量调用即生效');
        })
        .catch(function (err) {
            embedStatus('嵌入覆盖保存失败：' + err.message, 'error');
            showToast('嵌入覆盖保存失败：' + err.message);
        })
        .finally(function () { btnSaveEmbed.disabled = false; });
    });

    btnResetEmbed.addEventListener('click', function () {
        btnResetEmbed.disabled = true;
        fetchJson('/api/config/llm', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ resetEmbedding: true })
        })
        .then(function (data) {
            renderLlmConfig(data);
            showToast('嵌入覆盖已清除，回退 yml 静态配置');
        })
        .catch(function (err) {
            embedStatus('嵌入覆盖清除失败：' + err.message, 'error');
            showToast('清除失败：' + err.message);
        })
        .finally(function () { btnResetEmbed.disabled = false; });
    });

    // ===== 运行观测（量化日志）：llm-usage.jsonl 的调用/失败/token/耗时汇总 =====
    const btnRefreshMetrics = document.getElementById('btn-refresh-metrics');

    function loadMetrics() {
        fetchJson('/api/metrics/llm')
        .then(renderMetrics)
        .catch(function (err) {
            const sum = document.getElementById('metrics-summary');
            if (sum) sum.innerHTML = '<p class="empty-hint">读取失败：' + esc(err.message) + '</p>';
        });
    }

    function renderMetrics(m) {
        const sum = document.getElementById('metrics-summary');
        const byModel = document.getElementById('metrics-by-model');
        if (!sum || !byModel) return;
        sum.innerHTML = [
            metric('调用次数', m.calls || 0),
            metric('失败率', m.failureRate != null ? (m.failureRate * 100).toFixed(2) + '%' : '-'),
            metric('总 Tokens', formatNum(m.totalTokens)),
            metric('输入 / 输出', formatNum(m.promptTokens) + ' / ' + formatNum(m.completionTokens)),
            // 思考占比：仅当有供应商上报思考量时才显示（混用非思考模型时该列无意义）
            (m.reasoningCalls > 0
                ? metric('思考占比', (m.reasoningTokenRatio * 100).toFixed(1) + '%',
                    formatNum(m.reasoningTokens) + ' / ' + m.reasoningCalls + ' 次上报')
                : ''),
            metric('累计耗时', formatDuration(m.durationMs)),
            metric('平均耗时', formatDuration(m.averageDurationMs))
        ].join('');
        const entries = Object.entries(m.byModel || {});
        if (entries.length === 0) {
            byModel.innerHTML = '<p class="empty-hint">尚无调用记录（llm-usage.jsonl 为空或不存在）</p>';
            return;
        }
        const total = entries.reduce(function (acc, e) { return acc + e[1]; }, 0) || 1;
        byModel.innerHTML = entries.map(function (e) {
            return '<div class="metrics-model-row"><b class="mono">' + esc(e[0]) + '</b>'
                + '<span class="mono">' + e[1] + ' 次 · ' + (e[1] * 100 / total).toFixed(1) + '%</span></div>';
        }).join('');
    }

    function formatNum(n) {
        if (n == null) return '-';
        if (n >= 1e8) return (n / 1e8).toFixed(2) + ' 亿';
        if (n >= 1e4) return (n / 1e4).toFixed(1) + ' 万';
        return String(n);
    }

    function formatDuration(ms) {
        if (ms == null) return '-';
        if (ms >= 3600000) return (ms / 3600000).toFixed(1) + ' 小时';
        if (ms >= 60000) return (ms / 60000).toFixed(1) + ' 分钟';
        return (ms / 1000).toFixed(1) + ' 秒';
    }

    // ===== 批末体检呈现：overall 分级徽标 + 逐指标行（级别着色）+ 建议 =====
    function renderHealthReport(report) {
        const box = document.getElementById('job-health');
        if (!box) return;
        if (!report || !report.overall) {
            box.classList.add('hidden');
            box.innerHTML = '';
            return;
        }
        const lvColor = { INSUFFICIENT: '#a3adc2', OK: '#34d399', WATCH: '#fbbf24', DEGRADED: '#fb923c', CRITICAL: '#f87171' };
        const lvName = { INSUFFICIENT: '样本不足', OK: '健康', WATCH: '观察', DEGRADED: '劣化', CRITICAL: '危急' };
        const color = lvColor[report.overall] || '#8b93a7';
        let html = '<div class="list-header"><h3 class="status-title">批末体检'
            + '<span class="health-badge" style="color:' + color + '">' + esc(lvName[report.overall] || report.overall)
            + ' · ' + esc(report.overall) + '</span>'
            + '<span class="scene-key">样本 ' + (report.chapterCount != null ? report.chapterCount : '?') + ' 章</span></h3></div>';
        if (report.sampleStart != null && report.sampleEnd != null) {
            html += '<p class="settings-hint">续批判断依据为第 ' + esc(String(report.sampleStart)) + ' 至 '
                + esc(String(report.sampleEnd)) + ' 章。小批次向前补足 5 章，全书趋势另见全书体检。</p>';
        }
        html += '<div class="health-metrics">';
        (report.metrics || []).forEach(function (mt) {
            const c = lvColor[mt.level] || '#8b93a7';
            html += '<div class="health-metric">'
                + '<span class="health-level" style="color:' + c + '">' + esc(mt.level || '') + '</span>'
                + '<span class="health-label">' + esc(mt.label || '') + '</span>'
                + '<span class="health-value mono">' + esc(formatNum(mt.value)) + esc(mt.unit || '') + '</span>'
                + '<span class="health-target">' + esc(mt.healthyLine || '') + '</span>'
                + (mt.detail ? '<span class="health-detail">' + esc(mt.detail) + '</span>' : '')
                + '</div>';
        });
        html += '</div>';
        if (report.recommendations && report.recommendations.length > 0) {
            html += '<div class="health-recs"><b>建议</b><ul>'
                + report.recommendations.map(function (r) { return '<li>' + esc(r) + '</li>'; }).join('')
                + '</ul></div>';
        }
        box.innerHTML = html;
        box.classList.remove('hidden');
    }

    if (btnRefreshMetrics) btnRefreshMetrics.addEventListener('click', loadMetrics);

    // ===== Toast 通知 =====
    const toastEl = document.getElementById('toast');
    let toastTimer = null;

    function showToast(msg) {
        toastEl.textContent = msg;
        toastEl.classList.remove('hidden');
        if (toastTimer) clearTimeout(toastTimer);
        toastTimer = setTimeout(function () {
            toastEl.classList.add('hidden');
        }, 3000);
    }

    // ===== 工具函数 =====
    /**
     * HTML 转义。注意 textContent→innerHTML 只转义 & < >，**不转义引号**——
     * 直接拼进属性值时，书名/模型名里一个 " 就能闭合属性并注入事件处理器。
     * 正文与属性两个上下文共用本函数，故这里把引号一并转义。
     */
    function esc(s) {
        const d = document.createElement('div');
        d.textContent = s == null ? '' : String(s);
        return d.innerHTML.replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    // 统一 fetch 封装：响应非 JSON（服务重启中的 HTML 错误页等）给出友好提示
    function fetchJson(url, options) {
        return fetch(API_BASE + url, options).then(function (r) {
            var ct = (r.headers.get('content-type') || '').toLowerCase();
            // 状态码挂到 Error 上：调用方（轮询/更新检查）按 status 分支，
            // 不再依赖 "404 " 这样的消息前缀（HTML 错误页会被包装成别的文案，前缀永远匹配不上）
            if (ct.indexOf('application/json') === -1) {
                var notJson = new Error('服务暂不可用（' + r.status + '），请稍后重试');
                notJson.status = r.status;
                throw notJson;
            }
            return r.json().then(function (body) {
                if (!r.ok) {
                    var msg = body && body.message ? body.message : JSON.stringify(body);
                    var httpError = new Error(r.status + ' ' + msg);
                    httpError.status = r.status;
                    httpError.code = body && body.code;
                    throw httpError;
                }
                return body;
            });
        });
    }

    // ===== 资料索引管理（只接线；进入独立索引 tab 仅 refresh，不自动触发收费操作） =====
    const referenceIndexManager = window.ReferenceIndexManager ? window.ReferenceIndexManager.create({
        document: document,
        fetchJson: function (url, options) { return fetchJson(url, options); },
        confirm: function (message) { return window.confirm(message); },
        notify: function (message) { showToast(message); }
    }) : null;

    // ===== 书内工作区（作者维护与品质问题）=====
    // 独立组件：只做渲染与请求，状态与互斥由自身持有；app.js 只负责打开/关闭与注入工作台数据。
    let bookWorkspace = null;
    bookWorkspace = window.BookWorkspace ? window.BookWorkspace.create({
        document: document,
        fetchJson: function (url, options) { return fetchJson(url, options); },
        confirm: function (message) { return window.confirm(message); },
        notify: function (message) { showToast(message); },
        // 章节编辑器仍有未保存改动时，工作区的保存不得把上下文切走
        isExtraDirty: function () { return chapterHasUnsavedEdits || (chapterViewDiv.classList.contains('editing')
                && chapterSnapshotOnEnter != null && contentEdit.innerText !== chapterSnapshotOnEnter); },
        isExtraBusy: function () { return chapterSaving; },
        onStateChange: function () { syncBookNavigation(); },
        onTabChange: function () { syncBookNavigation(); },
        // 创作管理里的「定位正文 / 查看原文 / 跳到正文修改」统一走这里：
        // 切到正文页 → 打开那一章 → 高亮证据并显示来源卡片。
        openChapter: function (chapterNo, context) { return openChapterAtEvidence(chapterNo, context); }
    }) : null;
    function closeBook() {
        ++storyViewToken;
        ++chapterOperationToken;
        clearBookTransientUi();
        currentStoryDir = null;
        currentChapterNo = null;
        currentChapterRevision = null;
        chapterRevisionConflict = false;
        btnReloadChapter.classList.add('hidden');
        chapterSequence = [];
        chapterHasUnsavedEdits = false;
        chapterSaving = false;
        chapterSnapshotOnEnter = null;
        chapterViewDiv.classList.remove('editing');
        contentReadonly.classList.remove('conflict-latest');
        chapterViewDiv.classList.add('hidden');
        chapterListDiv.classList.remove('hidden');
        clearChapterLocate();
        saveResult.classList.add('hidden');
        if (bookWorkspace) bookWorkspace.open('');
        document.getElementById('book-workspace').classList.add('hidden');
        libraryList.classList.remove('hidden');
        syncBookNavigation();
    }

    document.getElementById('btn-back-stories').addEventListener('click', function () {
        if (chapterSaving) return;
        if (!bookWorkspace || bookWorkspace.canLeave()) closeBook();
    });
    syncBookNavigation();
    window.addEventListener('resize', syncBookLayout);
    if (typeof ResizeObserver !== 'undefined') {
        const bookLayoutObserver = new ResizeObserver(syncBookLayout);
        bookLayoutObserver.observe(document.querySelector('.app-main'));
    }
    document.getElementById('btn-refresh-chapters').addEventListener('click', function () {
        if (currentStoryDir) loadChapters(currentStoryDir);
    });
    document.getElementById('btn-refresh-runs').addEventListener('click', function () {
        if (currentStoryDir) {
            loadWorkbench(currentStoryDir);
            loadCheckpoints(currentStoryDir);
        }
    });

    // ===== 使用说明 =====
    const helpDialog = document.getElementById('help-dialog');
    const helpContent = document.getElementById('help-content');
    document.getElementById('btn-help').addEventListener('click', function () {
        helpDialog.showModal();
        helpContent.scrollTop = 0;
    });
    helpDialog.querySelectorAll('.help-toc a').forEach(function (link) {
        link.addEventListener('click', function (event) {
            event.preventDefault();
            const heading = helpDialog.querySelector(link.hash);
            heading.focus({ preventScroll: true });
            heading.scrollIntoView({ block: 'start' });
        });
    });

    // ===== 版本通知（左下角）=====
    // 逻辑：当前版本由本地后端 /api/app/version 提供；最新版本直接查 GitHub Releases API
    // （公开仓库 + 支持 CORS，无需后端中转）。检查失败不打扰用户，只在面板里如实显示原因。
    const btnUpdate = document.getElementById('btn-update');
    const updatePanel = document.getElementById('update-panel');
    const btnUpdateClose = document.getElementById('btn-update-close');
    const btnCheckUpdate = document.getElementById('btn-check-update');
    const updateCurrentVersion = document.getElementById('update-current-version');
    const updateLatestBadge = document.getElementById('update-latest-badge');
    const updateStatus = document.getElementById('update-status');
    const updateBody = document.getElementById('update-body');
    const updateDownloadLink = document.getElementById('update-download-link');
    const updateFabDot = document.getElementById('update-fab-dot');

    var appMeta = null;
    var updateChecked = false;
    /** 元信息读取结果：ok=正常 / legacy=后端没有该接口（装的是旧版） / unreachable=后端不可达 */
    var appMetaState = 'unreachable';

    /** 后端不可用时的兜底（旧版没有 /api/app/version，拿不到这些字段） */
    var FALLBACK_REPO = 'YoRengzh/Novel-factory';
    var FALLBACK_RELEASES_URL = 'https://github.com/YoRengzh/Novel-factory/releases/latest';

    function showUpdatePanel(show) {
        updatePanel.classList.toggle('hidden', !show);
    }

    /**
     * 读取本机后端版本。三种结果必须区分开，否则用户只会看到"请稍后重试"这种无意义提示：
     * 404 = 装的是旧版程序（没有这个接口）→ 应引导去更新，而不是重试；
     * 网络/解析失败 = 后端没起来或正在重启 → 重试有意义；
     * 其他 4xx/5xx = 后端内部错误 → 如实报状态码。
     */
    function loadAppMeta() {
        return fetch(API_BASE + '/api/app/version', { headers: { 'Accept': 'application/json' } })
            .then(function (r) {
                if (r.status === 404) {
                    appMetaState = 'legacy';
                    return null;
                }
                if (!r.ok) {
                    throw new Error('后端返回 HTTP ' + r.status);
                }
                return r.json();
            })
            .then(function (meta) {
                if (!meta) {
                    // 旧版后端：接口不存在。下载页兜底指向公开仓库
                    updateCurrentVersion.textContent = '旧版本';
                    updateDownloadLink.href = FALLBACK_RELEASES_URL;
                    return null;
                }
                appMeta = meta;
                appMetaState = 'ok';
                updateCurrentVersion.textContent = 'v' + meta.version;
                updateDownloadLink.href = meta.releasesUrl || FALLBACK_RELEASES_URL;
                return meta;
            })
            .catch(function (err) {
                appMetaState = 'unreachable';
                // 后端读不到版本时，壳（Electron）仍知道自己的版本——不能因此让整个
                // 更新入口退化成"读取失败"，那会把应用内更新的能力一起藏掉
                updateCurrentVersion.textContent = window.nfUpdater ? '由安装包提供' : '读取失败';
                updateDownloadLink.href = FALLBACK_RELEASES_URL;
                if (updateStatus && !updateChecked && !window.nfUpdater) {
                    updateStatus.textContent = '无法连接本机后端：' + (err && err.message ? err.message : '连接失败')
                        + '。请确认应用仍在运行，或稍后重试。';
                }
                return null;
            });
    }

    /** 版本比较：1.10.0 > 1.9.0（按数字段比较，不能直接字符串比） */
    function isNewer(latest, current) {
        var a = String(latest || '').replace(/^v/i, '').split('.').map(Number);
        var b = String(current || '').replace(/^v/i, '').split('.').map(Number);
        for (var i = 0; i < Math.max(a.length, b.length); i++) {
            var x = a[i] || 0, y = b[i] || 0;
            if (x > y) return true;
            if (x < y) return false;
        }
        return false;
    }

    /**
     * Release 正文渲染：只做最小安全渲染（标题/列表），其余按纯文本。
     *
     * <p>两个来源的正文形态不同，必须先归一：
     * <ul>
     *   <li>GitHub API 的 {@code body}：Markdown 原文（浏览器直连路径）</li>
     *   <li>electron-updater 的 {@code releaseNotes}：读的是 releases.atom 的 {@code <content>}，
     *       GitHub 已把正文转成 HTML 并转义（{@code &lt;p&gt;...&lt;/p&gt;}）——XML 解析后就是
     *       字面量 {@code <p>} 标签。不剥掉的话，页面上会把标签当正文原样显示出来</li>
     * </ul>
     * 剥标签只做文本层面处理（不注入 HTML），最后仍然走 esc()，避免 Release 正文成为 XSS 入口。
     */
    function renderReleaseNotes(md) {
        if (!md) return '<p class="empty-hint">该版本未填写更新说明。</p>';
        var text = normalizeReleaseHtml(String(md));
        return text.split('\n').map(function (line) {
            var t = line.trim();
            if (!t) return '';
            if (/^#{1,6}\s/.test(t)) {
                return '<div class="release-h">' + esc(t.replace(/^#{1,6}\s+/, '')) + '</div>';
            }
            if (/^[-*]\s/.test(t)) {
                return '<div class="release-li">· ' + esc(t.replace(/^[-*]\s+/, '')) + '</div>';
            }
            return '<div class="release-p">' + esc(t) + '</div>';
        }).join('');
    }

    /**
     * 把 Atom feed 风格的 HTML 片段归一成纯文本行：
     * 块级标签（p/div/br/li/h1-h6）转成换行，列表项加 "- " 前缀，其余标签剥掉，
     * 再把 HTML 实体（&lt; &amp; &quot; 等）解码回字符。
     */
    function normalizeReleaseHtml(raw) {
        if (raw.indexOf('<') === -1 && raw.indexOf('&') === -1) {
            return raw;
        }
        var s = raw
            // 列表项 → Markdown 列表，交给上面的 "- " 分支渲染成圆点
            .replace(/<li[^>]*>/gi, '\n- ')
            .replace(/<\/li>/gi, '')
            // 标题 → Markdown 标题，保留层级信息供 release-h 分支使用
            .replace(/<h([1-6])[^>]*>/gi, function (_m, n) { return '\n' + '#'.repeat(Number(n)) + ' '; })
            .replace(/<\/h[1-6]>/gi, '\n\n')
            // 段落/块级边界给空行：相邻 <p> 之间必须留出分隔，否则多段说明会挤成一片
            .replace(/<br\s*\/?>/gi, '\n')
            .replace(/<\/(p|div|ul|ol|blockquote)>/gi, '\n\n')
            .replace(/<(p|div|ul|ol|blockquote)[^>]*>/gi, '')
            // 剩余标签一律剥掉（含 code/strong/em 等行内标签）
            .replace(/<[^>]+>/g, '');
        // 实体解码：&amp; 必须最后解，否则 &amp;lt; 会被二次解码成 <
        s = s.replace(/&lt;/g, '<').replace(/&gt;/g, '>')
            .replace(/&quot;/g, '"').replace(/&#39;/g, "'")
            .replace(/&nbsp;/g, ' ')
            .replace(/&amp;/g, '&');
        // 收敛多余空行：连续空白行压成一行，避免正文之间出现大段空白
        return s.replace(/[ \t]+\n/g, '\n').replace(/\n{3,}/g, '\n\n').trim();
    }

    function checkUpdate() {
        btnCheckUpdate.disabled = true;
        updateStatus.textContent = '正在检查…';
        updateBody.innerHTML = '';
        updateLatestBadge.classList.add('hidden');
        updateDownloadLink.classList.add('hidden');
        hideInstallButton();

        var metaPromise = appMeta ? Promise.resolve(appMeta) : loadAppMeta();
        metaPromise.then(function (meta) {
            if (!meta) {
                // 后端不可用/旧版：版本号仍可从壳（Electron）拿到——优先走应用内更新，
                // 它不依赖 /api/app/version，只依赖安装包自带的 latest.yml；
                // 壳不支持（浏览器/开发模式）时仍要给出明确结论，不能静默什么都不做
                return checkViaShell(null).then(function (handled) {
                    if (handled) return;
                    updateStatus.textContent = '无法连接本机后端，请确认应用仍在运行后重试；'
                            + '也可点击「打开下载页」手动检查新版本。';
                    updateDownloadLink.classList.remove('hidden');
                    updateDownloadLink.href = FALLBACK_RELEASES_URL;
                });
            }
            return checkViaShell(meta).then(function (handled) {
                if (handled) return;
                // 壳不提供更新能力（浏览器访问 / 开发模式）：回退到 GitHub Releases 查询 + 下载页
                return checkViaGitHub(meta);
            });
        }).catch(function (err) {
            updateStatus.textContent = '检查失败：' + (err && err.message ? err.message : '网络不可达')
                + '。可点击「打开下载页」手动查看。';
            updateDownloadLink.classList.remove('hidden');
        }).finally(function () {
            btnCheckUpdate.disabled = false;
        });
    }

    /**
     * 应用内更新：经 Electron preload 暴露的 nfUpdater 检查/下载/安装。
     * 返回 true 表示"这条路径已接管"（无论有无新版本），调用方不必再查 GitHub；
     * 返回 false 表示壳不支持（浏览器直接打开页面、开发模式），调用方回退下载页。
     */
    function checkViaShell(meta) {
        var api = window.nfUpdater;
        if (!api) return Promise.resolve(false);
        return api.check().then(function (res) {
            if (!res || !res.supported) return false;
            updateChecked = true;
            // 当前版本以**安装包**为准（后端 app.version 与 electron version 是两处独立维护的，
            // 只改一处就会让比较基准漂移）；后端版本仅在壳拿不到时兜底
            var current = res.currentVersion || (meta && meta.version) || '';
            if (res.error) {
                // 壳能更新但检查失败（网络/缺少 latest.yml）：如实告知，并保留下载页兜底
                updateStatus.textContent = '应用内检查失败：' + res.error
                    + '。可点击「打开下载页」手动下载。';
                updateDownloadLink.classList.remove('hidden');
                return true;
            }
            if (res.version && isNewer(res.version, current)) {
                updateStatus.textContent = '发现新版本：v' + res.version + '（当前 v' + current + '）';
                updateLatestBadge.classList.remove('hidden');
                showInstallButton('下 载 更 新');
                updateBody.innerHTML = renderReleaseNotes(
                    typeof res.releaseNotes === 'string' ? res.releaseNotes : '');
                updateFabDot.classList.add('has-update');
            } else {
                updateStatus.textContent = '已是最新版本（v' + (current || res.currentVersion) + '）。';
                updateBody.innerHTML = '<p class="empty-hint">当前无需更新。</p>';
            }
            return true;
        }).catch(function () {
            return false;
        });
    }

    /** 浏览器/开发模式路径：查 GitHub Releases 判断版本，提供下载页（无法直接安装） */
    function checkViaGitHub(meta) {
        // 后端起不来（meta=null）+ 壳不支持应用内更新时也会走到这里，不能直接解引用
        meta = meta || { version: '', repo: FALLBACK_REPO, releasesUrl: FALLBACK_RELEASES_URL };
        var currentVersion = String(meta.version || '').trim();
        if (!currentVersion) {
            updateStatus.textContent = '无法确定当前版本（本机后端不可用且安装包未提供版本）。'
                    + '可点击「打开下载页」手动核对。';
            updateDownloadLink.classList.remove('hidden');
            updateDownloadLink.href = meta.releasesUrl || FALLBACK_RELEASES_URL;
            return Promise.resolve();
        }
        return fetch('https://api.github.com/repos/' + (meta.repo || FALLBACK_REPO) + '/releases/latest', {
            headers: { 'Accept': 'application/vnd.github+json' }
        }).then(function (r) {
            if (!r.ok) {
                throw new Error(r.status === 404
                    ? '仓库尚未发布任何 Release'
                    : 'GitHub 返回 ' + r.status);
            }
            return r.json();
        }).then(function (release) {
            var latest = String(release.tag_name || '').replace(/^v/i, '');
            updateChecked = true;
            if (isNewer(latest, meta.version)) {
                updateStatus.textContent = '发现新版本：v' + latest + '（当前 v' + meta.version + '）'
                    + '。浏览器打开时无法自动安装，请下载安装包后覆盖安装。';
                updateLatestBadge.classList.remove('hidden');
                updateDownloadLink.classList.remove('hidden');
                updateDownloadLink.href = release.html_url || meta.releasesUrl;
                updateBody.innerHTML = renderReleaseNotes(release.body);
                updateFabDot.classList.add('has-update');
            } else {
                updateStatus.textContent = '已是最新版本（v' + meta.version + '）。';
                updateBody.innerHTML = '<p class="empty-hint">当前无需更新。</p>';
            }
        });
    }

    // ===== 应用内更新的下载/安装按钮 =====
    // 与"打开下载页"并列：前者能一步装完，后者是壳不支持时的兜底。
    var btnInstall = document.getElementById('btn-install-update');
    var shellDownloaded = false;

    function showInstallButton(label) {
        if (!btnInstall) return;
        btnInstall.textContent = label || '下 载 更 新';
        btnInstall.classList.remove('hidden');
        btnInstall.disabled = false;
    }

    function hideInstallButton() {
        shellDownloaded = false;
        if (!btnInstall) return;
        btnInstall.classList.add('hidden');
        btnInstall.disabled = false;
    }

    if (btnInstall && window.nfUpdater) {
        btnInstall.addEventListener('click', function () {
            if (shellDownloaded) {
                btnInstall.disabled = true;
                updateStatus.textContent = '正在退出并安装，应用会自动重启…';
                Promise.resolve(window.nfUpdater.install()).then(function (res) {
                    if (res && res.ok === false) {
                        btnInstall.disabled = false;
                        updateStatus.textContent = '安装失败：' + (res.error || '未知错误');
                    }
                });
                return;
            }
            btnInstall.disabled = true;
            updateStatus.textContent = '正在下载更新包…';
            window.nfUpdater.download().then(function (res) {
                if (res && res.ok) {
                    // 进度由 updater:event 的 progress/downloaded 驱动，这里不重复设置
                    return;
                }
                btnInstall.disabled = false;
                btnInstall.textContent = '下 载 更 新';   // 失败后别把按钮永久留在“下载中 x%”
                updateStatus.textContent = '下载失败：' + (res && res.error ? res.error : '未知错误')
                    + '。可点击「打开下载页」手动下载。';
                updateDownloadLink.classList.remove('hidden');
            }).catch(function (err) {
                btnInstall.disabled = false;
                btnInstall.textContent = '下 载 更 新';
                updateStatus.textContent = '下载失败：' + (err && err.message ? err.message : '未知错误')
                    + '。可点击「打开下载页」手动下载。';
                updateDownloadLink.classList.remove('hidden');
            });
        });

        window.nfUpdater.onEvent(function (evt) {
            if (!evt) return;
            if (evt.type === 'progress') {
                updateStatus.textContent = '正在下载更新包… ' + evt.percent + '%';
                if (btnInstall) btnInstall.textContent = '下 载 中 ' + evt.percent + '%';
            } else if (evt.type === 'downloaded') {
                shellDownloaded = true;
                updateStatus.textContent = '更新包已下载完成（v' + (evt.version || '') + '），点击按钮安装并重启。';
                showInstallButton('安 装 并 重 启');
            } else if (evt.type === 'error') {
                updateStatus.textContent = '更新出错：' + (evt.message || '未知错误')
                    + '。可点击「打开下载页」手动下载。';
                updateDownloadLink.classList.remove('hidden');
                if (btnInstall) btnInstall.disabled = false;
            } else if (evt.type === 'not-available') {
                updateStatus.textContent = '已是最新版本。';
            }
        });
    }

    if (btnUpdate) {
        btnUpdate.addEventListener('click', function () {
            var willShow = updatePanel.classList.contains('hidden');
            showUpdatePanel(willShow);
            if (willShow && !updateChecked) { checkUpdate(); }
        });
    }
    if (btnUpdateClose) {
        btnUpdateClose.addEventListener('click', function () { showUpdatePanel(false); });
    }
    if (btnCheckUpdate) {
        btnCheckUpdate.addEventListener('click', checkUpdate);
    }

    // ===== 浮动返回按钮：给宿主卡片加让位 class =====
    // 按钮是 fixed 定位（脱离文档流），卡片需要加宽左内边距，否则按钮会压在正文上。
    // 用 JS 显式挂 class 而不是 CSS :has()——Electron 内置 Chromium 版本不一。
    document.querySelectorAll('.btn-back-floating').forEach(function (btn) {
        var card = btn.closest('.content-card');
        if (card) card.classList.add('with-floating-back');
    });

    // ===== 初始化 =====
    var savedTheme = 'night';
    try { savedTheme = localStorage.getItem(THEME_KEY) || 'night'; } catch (e) {}
    // 持久化归一化后的值：旧版存的是 light/dark，若不回写，每次启动都要再映射一遍，
    // 且 localStorage 里长期留着过时词汇（排查主题问题时容易被误导）
    applyTheme(savedTheme, true);
    restoreJob();
    autoGrowAll();
    // 启动即探测后端版本：旧版后端（无 /api/app/version）会在这里被识别出来，
    // 用户点开通知面板就能直接看到"当前安装的版本较旧"，而不是等到点检查才报错
    loadAppMeta().then(function (meta) {
        if (!meta && appMetaState === 'legacy' && updateStatus) {
            if (window.nfUpdater) {
                // 装了壳：后端旧版不影响应用内更新——版本号由安装包自带，直接查
                updateStatus.textContent = '本机后端版本较旧，正在检查安装包更新…';
                checkUpdate();
            } else {
                updateStatus.textContent = '当前安装的版本较旧（后端没有版本接口），无法自动比对。'
                    + '请点击「打开下载页」获取最新版本。';
                updateDownloadLink.classList.remove('hidden');
                updateDownloadLink.href = FALLBACK_RELEASES_URL;
            }
        }
    });
})();
