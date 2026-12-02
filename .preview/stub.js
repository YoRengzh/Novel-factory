// 仅用于本地视觉预览的假数据桩：不修改任何产品代码。
// 拦截 fetch 返回假故事数据，让真实 app.js / book-workspace.js 跑起来看效果。
(function () {
    'use strict';

    const chapterTitles = ['雨夜来客', '旧信', '渡口', '断桥', '归途', '灯火', '残局'];
    const chapters = chapterTitles.map((title, index) => ({
        chapterNo: index + 1, title, contentLength: 1800 + index * 120
    }));

    // 第 4 章正文：故意放两处相同证据，用来演示「上一处 / 下一处」
    const body = [
        '雨下了一整夜，檐水顺着瓦沟连成一条不断的线。',
        '',
        '甲推开门，肩上落满水珠。他低声说：“信不在我这里。”屋里没有人应声，桌上的灯晃了一下。',
        '',
        '他站了很久，才承认自己拿走了信。他说这话时看着地板，声音低得几乎听不见。',
        '',
        '窗外有车驶过，光扫过墙面，又退回去。乙在楼下等着，手里的伞一直没有撑开。',
        '',
        '“东西呢。”乙问。',
        '',
        '甲没有回答。他从怀里取出那封信，信封的边角已经磨毛了。',
        '',
        '“我承认自己拿走了信。”甲说，“但我没有拆。”',
        '',
        '乙接过信，对着路灯看了看封口，才把它放进外套内袋。',
        '',
        '两个人一前一后下了楼。门在身后合上，没有发出声音。',
        '',
        '雨还在下。'
    ].join('\n');

    const authoring = {
        settings: {
            novel_title: '雨夜', theme: '悬疑', style: '克制冷静', perspective: '第三人称限知',
            targetAudience: '成年读者', tone: '阴冷压抑', worldSetting: '现代都市，南方多雨的城市。',
            protagonist: '甲', outline: '一封信引发的连锁反应，两个人的旧账在雨夜里摊开。',
            chapterGoal: '交代来信的来历与甲的态度', characterProfiles: ''
        },
        revision: 'rev-7',
        basis: 'b'.repeat(64),
        snapshot: {
            schemaVersion: 2, revision: 'rev-7', hash: 'c'.repeat(64), effectiveFromChapter: 8,
            settingsOverrides: {}, entries: [], characterDepthMode: 'OBSERVE', characterExecution: null
        },
        activeSnapshot: {
            schemaVersion: 2, revision: 'rev-7', hash: 'c'.repeat(64), effectiveFromChapter: 8,
            settingsOverrides: {}, entries: [], characterDepthMode: 'OBSERVE', characterExecution: null
        },
        sources: [
            {
                id: 'src-1', kind: 'CHARACTER', entityName: '甲', currentState: '否认拿走信',
                sourceChapter: 4, sourceHash: 'd'.repeat(64),
                evidence: '他站了很久，才承认自己拿走了信。', verified: true
            },
            {
                id: 'src-2', kind: 'ITEM', entityName: '那封信', currentState: '封口未拆，边角磨毛',
                sourceChapter: 4, sourceHash: 'd'.repeat(64),
                evidence: '信封的边角已经磨毛了。', verified: true
            },
            {
                id: 'src-3', kind: 'FACTION', entityName: '乙所在的公司', currentState: '暗中追查旧账',
                sourceChapter: 2, sourceHash: null,
                evidence: null, verified: false
            }
        ],
        effectiveFromChapter: 8
    };

    const workbench = {
        novelTitle: '雨夜',
        storyOverview: '一封信引发的连锁反应，两个人的旧账在雨夜里摊开。',
        chapterCount: 7,
        metrics: {
            totalWords: 14200, averageChapterWords: 2028, pendingFactCount: 1,
            unresolvedForeshadowCount: 2, unresolvedQualityDebtCount: 1, continuityConflictCount: 0
        },
        characters: [{ name: '甲', status: '否认拿走信', lastChapterNo: 4, evidence: '他站了很久，才承认自己拿走了信。' }],
        items: [{ name: '那封信', status: '封口未拆', lastChapterNo: 4, evidence: '信封的边角已经磨毛了。' }],
        factions: [],
        foreshadowing: [{ chapterNo: 2, content: '乙手里的伞一直没有撑开' }],
        characterApplications: [
            { chapterNo: 4, mode: 'OBSERVE', profilesInjected: 0, fieldsInjected: 0, revision: 'rev-7' }
        ],
        characterObservations: [],
        pendingFacts: [{ name: '丙', status: '身份待确认', evidence: null }],
        qualityDebts: [{ chapterNo: 6, resolved: false }],
        causalityPlanMode: 'OFF', causalityAuditMode: 'OFF'
    };

    // 质量问题：演示「跳到正文修改」入口（证据故意用正文里的另一句）
    const qualityIssues = {
        issues: [{
            id: 'issue-1', chapterNo: 4, sourceHash: 'e'.repeat(64),
            dimension: '一致性', severity: '中',
            description: '甲对信的状态前后表述不一致：先说"没有拆"，后文却暗示已读过内容。',
            evidence: '但我没有拆。',
            suggestion: '补一句说明他如何知道信中内容，或删掉后文的暗示。',
            systemResolved: false,
            disposition: { state: 'OPEN', note: '', revision: 'disp-1' },
            recheck: null,
            currentContentHash: 'f'.repeat(64), currentManuscriptHash: 'd'.repeat(64),
            acceptedManuscriptHash: null, planHash: null
        }]
    };

    const routes = [
        [/\/api\/stories\/?$/, () => [{
            storyDirName: 'yuye', novelTitle: '雨夜', chapterCount: 7,
            lastModifiedMs: Date.now(), activeJob: false
        }]],
        [/\/api\/stories\/[^/]+\/chapters\/\d+$/, match => {
            const no = Number(match[0].split('/').pop());
            return { chapterNo: no, title: chapterTitles[no - 1], content: body };
        }],
        [/\/api\/stories\/[^/]+\/chapters$/, () => chapters],
        [/\/api\/stories\/[^/]+\/workbench$/, () => workbench],
        [/\/api\/stories\/[^/]+\/authoring$/, () => authoring],
        [/\/api\/stories\/[^/]+\/quality-issues$/, () => qualityIssues],
        [/\/api\/stories\/[^/]+\/checkpoints$/, () => []],
        [/\/api\/stories\/[^/]+\/facts\/.*$/, () => []],
        [/\/api\/stories\/[^/]+\/resume$/, () => ({})],
        [/\/api\/stories\/[^/]+\/plan$/, () => ({})]
    ];

    const realFetch = window.fetch.bind(window);
    window.fetch = function (url, options) {
        const path = String(url).split('?')[0];
        for (const [pattern, build] of routes) {
            const match = pattern.exec(path);
            if (match) {
                return Promise.resolve(new Response(JSON.stringify(build(match)), {
                    status: 200, headers: { 'Content-Type': 'application/json' }
                }));
            }
        }
        // 保存正文等写请求：假装成功，方便演示「保存后卡片状态变化」
        if (options && options.method && options.method !== 'GET') {
            return Promise.resolve(new Response(JSON.stringify({ saved: true, summaryUpdated: false }), {
                status: 200, headers: { 'Content-Type': 'application/json' }
            }));
        }
        return Promise.resolve(new Response('{}', {
            status: 200, headers: { 'Content-Type': 'application/json' }
        }));
    };

    // 打开页面后自动进入小说库，省去手工点击
    window.addEventListener('load', function () {
        setTimeout(function () {
            const tab = document.querySelector('[data-tab="library"]');
            if (tab) tab.click();
        }, 80);
    });
}());
