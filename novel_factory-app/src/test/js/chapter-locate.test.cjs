'use strict';
// 来源定位的离线回归：不启动服务、不访问网络、不读写真实故事目录。
//
// 重点守一条不变量：标黄之后从正文区读回来的文字必须与原文逐字相同。
// 保存链路读的就是 contentReadonly 的文本，差一个字符就等于把用户"只是看了一眼"的正文改坏了。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const root = path.resolve(__dirname, '../../../..');
const staticRoot = path.join(root, 'novel_factory-app/src/main/resources/static');
const app = fs.readFileSync(path.join(staticRoot, 'app.js'), 'utf8');

/** 从 app.js 里按名字切出一个函数的源码（与 navigation.test.cjs 同一手法） */
function functionSource(name) {
    const start = app.indexOf('    function ' + name + '(');
    assert.ok(start >= 0, 'app.js 必须存在函数：' + name);
    const end = app.indexOf('\n    }', start) + 6;
    assert.ok(end > start, '函数体必须闭合：' + name);
    return app.slice(start, end);
}
function between(start, end) {
    const a = app.indexOf(start), b = app.indexOf(end, a);
    assert.ok(a >= 0 && b > a, 'app.js 区块边界必须存在：' + start);
    return app.slice(a, b);
}

/**
 * 极简 DOM：只需要 createElement / createTextNode / appendChild / replaceChildren / textContent。
 * 刻意不实现 innerHTML —— 正文渲染一旦退回 innerHTML 拼字符串，这里会立刻暴露。
 */
class TextNode {
    constructor(value) { this.nodeType = 3; this._text = String(value); }
    get textContent() { return this._text; }
    set textContent(value) { this._text = String(value); }
}
class Element {
    constructor(tagName) {
        this.tagName = tagName.toUpperCase(); this.nodeType = 1; this.children = []; this.parentElement = null;
    }
    get textContent() { return this.children.map(child => child.textContent).join(''); }
    set textContent(value) { this.replaceChildren(); this.appendChild(new TextNode(value)); }
    appendChild(child) { child.parentElement = this; this.children.push(child); return child; }
    replaceChildren(...children) { this.children = []; children.forEach(child => this.appendChild(child)); }
    querySelectorAll(selector) {
        const match = node => selector === 'mark' ? node.tagName === 'MARK' : true;
        const found = [];
        const walk = node => node.children.forEach(child => {
            if (child.nodeType === 1 && match(child)) found.push(child);
            if (child.nodeType === 1) walk(child);
        });
        walk(this);
        return found;
    }
    scrollIntoView() { this.scrolled = true; }
}

function loadLocate() {
    const sandbox = {
        document: {
            createElement: tag => new Element(tag),
            createTextNode: value => new TextNode(value)
        }
    };
    const source = functionSource('normalizeWithMap') + '\n'
        + functionSource('splitEvidenceSegments') + '\n'
        + functionSource('locateSegmentedEvidence') + '\n'
        + functionSource('locateEvidence') + '\n'
        + functionSource('renderChapterWithRanges') + '\n'
        + 'globalThis.api = { normalizeWithMap, splitEvidenceSegments, locateEvidence, renderChapterWithRanges };';
    const vm = require('node:vm');
    const context = vm.createContext(sandbox);
    vm.runInContext(source, context);
    return sandbox.api;
}

const api = loadLocate();

test('第一档：一字不差命中，并报出全部出现位置', () => {
    const content = '他推门进来。甲承认自己拿走了信。屋里安静下来。甲承认自己拿走了信。';
    const result = api.locateEvidence(content, '甲承认自己拿走了信。');
    assert.equal(result.tier, 'EXACT');
    assert.equal(result.ranges.length, 2, '两处相同证据都要报出来');
    result.ranges.forEach(range => assert.equal(content.slice(range.start, range.end), '甲承认自己拿走了信。'));
});

test('第二档：空白与引号/标点写法不同仍能定位，且区间回指原文', () => {
    const content = '他低声说：“信不在我这里。”然后转身走了。';
    // 证据里换了引号、多了空格、句号换成半角
    const evidence = '他低声说: "信不在我这里."然后转身走了.';
    const result = api.locateEvidence(content, evidence);
    assert.equal(result.tier, 'NORMALIZED', '只差格式时必须落到归一化档，不能直接判失败');
    assert.equal(result.ranges.length, 1);
    const hit = content.slice(result.ranges[0].start, result.ranges[0].end);
    assert.ok(hit.includes('信不在我这里'), '归一化区间必须覆盖原句');
    assert.ok(content.includes(hit), '区间必须是原文的真实子串');
});

test('第三档：省略号分段定位，取最小包围区间', () => {
    const content = '开场一段。甲承认自己拿走了信。中间插了很多别的情节。乙随后离开了房间。收尾。';
    const evidence = '甲承认自己拿走了信……乙随后离开了房间。';
    const result = api.locateEvidence(content, evidence);
    assert.equal(result.tier, 'SEGMENTED');
    assert.equal(result.ranges.length, 1);
    const hit = content.slice(result.ranges[0].start, result.ranges[0].end);
    assert.ok(hit.startsWith('甲承认自己拿走了信'), '包围区间应从首个命中段开始');
    assert.ok(hit.endsWith('乙随后离开了房间。'), '包围区间应到末个命中段结束');
});

test('分段只命中一段时判失败：不许拿半句话冒充定位成功', () => {
    const content = '甲承认自己拿走了信。后面全是别的内容。';
    const evidence = '甲承认自己拿走了信……这段正文里根本没有的第二段。';
    const result = api.locateEvidence(content, evidence);
    assert.equal(result.tier, 'MISSING', '只命中一段说明其余内容已不在正文里，不能标成功');
    assert.equal(result.ranges.length, 0);
});

test('找不到就是找不到：正文被改过、证据为空都返回 MISSING 且零区间', () => {
    // 结果来自 vm 沙箱，跨上下文比较用字段而不是 deepEqual（数组原型不同）
    for (const [content, evidence] of [['完全不同的正文', '原来的那句话。'], ['', '任意证据'],
        ['有正文', ''], ['有正文', '   ']]) {
        const result = api.locateEvidence(content, evidence);
        assert.equal(result.tier, 'MISSING', '找不到必须老实报 MISSING：' + JSON.stringify([content, evidence]));
        assert.equal(result.ranges.length, 0, 'MISSING 不得带任何高亮区间');
    }
});

test('归一化定位在生僻字之前、之后或跨过生僻字时保留原文 UTF-16 范围', () => {
    for (const [content, evidence, expected] of [
        ['𠮷从雨夜归来。', '从雨夜归来.', '从雨夜归来。'],
        ['姓名是𠮷。有人来访', '姓名是𠮷.', '姓名是𠮷。'],
        ['敲了门。𠮷出来了。', '敲了门.', '敲了门。']
    ]) {
        const {tier, ranges} = api.locateEvidence(content, evidence);
        assert.equal(tier, 'NORMALIZED');
        assert.equal(ranges.length, 1);
        assert.ok(Number.isInteger(ranges[0].start) && Number.isInteger(ranges[0].end));
        const el = new Element('div');
        api.renderChapterWithRanges(el, content, ranges);
        assert.equal(el.querySelectorAll('mark')[0].textContent, expected);
        assert.equal(el.textContent, content);
    }
});

test('分段定位拒绝倒序、缺段和复用同一段正文', () => {
    for (const [content, evidence] of [
        ['门上编号。屋内点灯。', '屋内点灯……门上编号'],
        ['屋内点灯。锁上了门。', '屋内点灯……没有的句子……锁上了门'],
        ['屋内点灯。锁上了门。', '屋内点灯……屋内点灯'],
        ['屋内点灯。锁上了门。', '屋内点灯……雨……锁上了门']
    ]) {
        const result = api.locateEvidence(content, evidence);
        assert.equal(result.tier, 'MISSING');
        assert.equal(result.ranges.length, 0);
    }
});

test('分段定位使用有序片段中原文最短的覆盖范围，允许两个独立的相同命中', () => {
    const content = '𠮷在屋内点灯。很远很远。上锁了。什么声音。屋内点灯，上锁了。';
    const {tier, ranges} = api.locateEvidence(content, '屋内点灯……上锁了.');
    assert.equal(tier, 'SEGMENTED');
    assert.equal(content.slice(ranges[0].start, ranges[0].end), '屋内点灯，上锁了。');

    const repeated = '屋内点灯。他出去了。屋内点灯。';
    const match = api.locateEvidence(repeated, '屋内点灯……屋内点灯.');
    assert.equal(match.tier, 'SEGMENTED');
    assert.equal(repeated.slice(match.ranges[0].start, match.ranges[0].end), repeated);
});

test('渲染不变量：标黄后 textContent 与原文逐字相同（保存链路读的就是它）', () => {
    const samples = [
        '他推门进来。\n甲承认自己拿走了信。\n屋里安静下来。',
        '没有命中的纯文本，\n换行也要原样保留。',
        '  前后都有空格  \n\n还有空行',
        '多行\r\n混合\n换行'
    ];
    for (const content of samples) {
        const el = new Element('div');
        const {tier, ranges} = api.locateEvidence(content, '甲承认自己拿走了信。');
        api.renderChapterWithRanges(el, content, ranges);
        assert.equal(el.textContent, content, '标黄前后文字必须一字不差：' + JSON.stringify(content));
        if (tier === 'EXACT') {
            const marks = el.querySelectorAll('mark');
            assert.equal(marks.length, 1);
            assert.equal(marks[0].textContent, '甲承认自己拿走了信。');
        }
    }
});

test('渲染不变量：多处命中与相邻命中都不丢字不重字', () => {
    const content = '甲甲甲甲';
    const el = new Element('div');
    // 人为给重叠区间：只保留先到的，绝不能切出重复文字
    api.renderChapterWithRanges(el, content, [{start: 0, end: 2}, {start: 1, end: 3}, {start: 3, end: 4}]);
    assert.equal(el.textContent, content, '重叠区间不得造成文字重复或丢失');

    const adjacent = new Element('div');
    api.renderChapterWithRanges(adjacent, 'abcd', [{start: 0, end: 2}, {start: 2, end: 4}]);
    assert.equal(adjacent.textContent, 'abcd');
    assert.equal(adjacent.querySelectorAll('mark').length, 2, '相邻区间应各自成 mark');
});

test('渲染不变量：越界与非法区间被丢弃，不抛错也不改文字', () => {
    const content = '只有这些字。';
    const el = new Element('div');
    api.renderChapterWithRanges(el, content, [
        {start: -5, end: 3}, {start: 0, end: 999}, {start: 4, end: 4}, {start: 2, end: 1}
    ]);
    assert.equal(el.textContent, content, '非法区间必须被忽略，正文保持原样');
    assert.equal(el.querySelectorAll('mark').length, 0);
});

test('渲染不变量：空正文与空区间不产生多余节点', () => {
    const el = new Element('div');
    api.renderChapterWithRanges(el, '', []);
    assert.equal(el.textContent, '');
    assert.equal(el.children.length, 0);

    const plain = new Element('div');
    api.renderChapterWithRanges(plain, '原样正文', null);
    assert.equal(plain.textContent, '原样正文');
    assert.equal(plain.children.length, 1, '无区间时只产生一个文本节点');
});

test('正文渲染绝不使用 innerHTML：正文是模型生成的，拼字符串会有注入风险', () => {
    const source = functionSource('renderChapterWithRanges');
    assert.ok(!/innerHTML/.test(source), '正文渲染不得出现 innerHTML');
    assert.match(source, /createTextNode/, '正文必须用 Text 节点拼接');
    assert.match(source, /createElement\('mark'\)/, '高亮必须用 createElement + textContent');
});

test('归一化映射回原文下标：映射严格递增，空白不参与且每个下标都指向真实字符', () => {
    const source = ' 甲 说 ：\u201c好\u201d ';
    const {text, map} = api.normalizeWithMap(source);
    assert.equal(text, '甲说:"好"', '空白被去掉，引号与冒号统一');
    assert.equal(map.length, text.length, '每个归一化字符都要有对应的原文下标');
    for (let i = 0; i < map.length; i++) {
        assert.ok(map[i] >= 0 && map[i] < source.length, '下标必须落在原文范围内');
        assert.ok(!/\s/.test(source[map[i]]), '空白字符不应进入映射');
        if (i > 0) assert.ok(map[i] > map[i - 1], '映射必须严格递增，否则区间回查会错位');
    }
    // 未被归一化改写的字符，原文与归一化结果一致
    assert.equal(source[map[0]], '甲');
    assert.equal(source[map[1]], '说');
});

test('定位入口接线：三处按钮共用的 openChapter 已注入 BookWorkspace', () => {
    assert.match(app, /openChapter:\s*function \(chapterNo, context\)/,
        'BookWorkspace.create 必须提供 openChapter，否则按钮点了会报 options.openChapter is not a function');
    const section = functionSource('openChapterAtEvidence');
    assert.match(section, /chapterSwitchBlocked\(/, '定位跳转必须复用切章闸门，不能绕过未保存检查');
    assert.match(section, /selectTab\('chapters'\)/, '定位前必须切到正文页');
    assert.match(section, /chapterSequence\.includes\(chapterNo\)/, '章号必须先在目录里存在');
});

test('卡片骨架齐全：定位结果、前后跳转、重新定位、进入编辑、关闭', () => {
    const html = fs.readFileSync(path.join(staticRoot, 'index.html'), 'utf8');
    for (const id of ['chapter-issue-context', 'chapter-issue-title', 'chapter-issue-state',
        'chapter-issue-description', 'chapter-issue-evidence', 'btn-locate-prev', 'btn-locate-next',
        'btn-locate-retry', 'btn-locate-edit', 'btn-locate-close']) {
        assert.equal([...html.matchAll(new RegExp('\\bid="' + id + '"', 'g'))].length, 1, '卡片元素必须唯一存在：' + id);
    }
    // 卡片必须在正文区里，不能挂在目录页
    const contextAt = html.indexOf('id="chapter-issue-context"');
    const viewAt = html.indexOf('id="chapter-view"');
    assert.ok(viewAt > 0 && contextAt > viewAt, '定位卡片必须在 chapter-view 内部');
});

// ===== 端到端接线：真实 app.js 函数 + 假 DOM，验证点击后真的翻章并高亮 =====
const vm = require('node:vm');

/** 复用 navigation.test.cjs 的 DOM/网络替身思路，但只保留定位需要的最小面 */
function locateHarness(content) {
    const elements = Object.create(null);
    const makeElement = id => {
        const el = {
            id, className: '', value: '', disabled: false, dataset: {},
            children: [], listeners: {}, scrolled: false, blurred: false, _text: '',
            classList: {
                _set: new Set(),
                contains(key) { return this._set.has(key); },
                add(...keys) { keys.forEach(key => this._set.add(key)); },
                remove(...keys) { keys.forEach(key => this._set.delete(key)); },
                toggle(key, force) { const on = force === undefined ? !this._set.has(key) : !!force; on ? this._set.add(key) : this._set.delete(key); return on; }
            },
            // textContent 与真实 DOM 同语义：由「自身文本 + 子节点文本」合成，
            // 这样标黄后读回来的字符串就能反映是否丢字/重字。
            get textContent() { return this._text + this.children.map(child => child.textContent ?? '').join(''); },
            set textContent(value) { this._text = String(value); this.children = []; },
            appendChild(child) { this.children.push(child); return child; },
            replaceChildren(...children) { this._text = ''; this.children = children; },
            addEventListener(type, listener) { (this.listeners[type] ||= []).push(listener); },
            querySelectorAll() { return []; },
            scrollIntoView() { this.scrolled = true; },
            focus() {}, select() {}, blur() { this.blurred = true; },
            setAttribute() {}, getAttribute() { return null; }
        };
        elements[id] = el;
        return el;
    };
    for (const id of ['chapter-navigation', 'btn-prev-chapter', 'btn-next-chapter', 'chapter-jump-input',
        'btn-jump-chapter', 'chapter-jump-hint', 'chapter-issue-context', 'chapter-issue-title',
        'chapter-issue-state', 'chapter-issue-description', 'chapter-issue-evidence', 'btn-locate-prev',
        'btn-locate-next', 'btn-locate-retry', 'btn-locate-edit', 'btn-locate-close', 'chapter-view',
        'chapter-list', 'chapter-view-title', 'chapter-content-readonly', 'chapter-content-edit',
        'btn-edit', 'btn-save', 'btn-save-rebuild', 'btn-cancel-edit', 'btn-rebuild-memory', 'save-result',
        'book-panel-chapters', 'book-workspace', 'tab-library', 'library-list']) makeElement(id);
    elements['chapter-content-readonly'].textContent = content;
    elements['chapter-view'].classList.add('hidden');
    elements['book-workspace'].classList.remove('hidden');
    elements['tab-library'].classList.add('active');

    const requests = [];
    const toasts = [];
    const workspace = { selectTab: () => true, isBusy: () => false };
    const doc = {
        getElementById: id => elements[id] || null,
        createElement: tag => ({ tagName: tag.toUpperCase(), textContent: '', children: [], appendChild(child) { this.children.push(child); } }),
        createTextNode: value => ({ nodeType: 3, textContent: String(value) }),
        querySelectorAll: () => [], querySelector: () => null
    };
    const context = vm.createContext({
        document: doc,
        window: { getSelection: () => null, confirm: () => true, innerWidth: 1280, innerHeight: 900 },
        setTimeout: () => 0, clearTimeout: () => {},
        showToast: message => toasts.push(message), esc: value => String(value),
        // 被测函数按全局名读取这些宿主状态，必须在求值前就注入
        bookWorkspace: workspace, currentStoryDir: 'book-a', chapterSequence: [1, 2, 3],
        currentChapterNo: 1, chapterSaving: false, chapterHasUnsavedEdits: false, storyViewToken: 0,
        isBookChapterVisible: () => !elements['chapter-view'].classList.contains('hidden'),
        fetchJson: (url, options) => {
            requests.push({url, options});
            if (/\/chapters\/\d+$/.test(url)) return Promise.resolve({chapterNo: Number(url.split('/').pop()), title: '目标章', content});
            return Promise.resolve({});
        }
    });
    const block = between('    // ===== 来源定位：从创作管理追到正文的那一句证据 =====', '    // ===== 段落级编辑：');
    vm.runInContext(block + '\n' + functionSource('chapterSwitchBlocked') + '\n'
        + functionSource('isOpenChapter') + '\n'
        + functionSource('clearBookTransientUi') + '\n' + functionSource('hideChapterNav') + '\n'
        + functionSource('clearChapterJumpHint') + '\n' + functionSource('showChapterJumpHint') + '\n'
        + 'globalThis.navigation = { openChapterAtEvidence, clearChapterLocate, state: () => chapterLocate };', context);
    // DOM 替身同样挂到全局：被测函数按名字读取
    context.chapterViewDiv = elements['chapter-view'];
    context.chapterListDiv = elements['chapter-list'];
    context.contentReadonly = elements['chapter-content-readonly'];
    context.contentEdit = elements['chapter-content-edit'];
    context.chapterViewTitle = elements['chapter-view-title'];
    context.saveResult = elements['save-result'];
    context.btnEdit = elements['btn-edit']; context.btnSave = elements['btn-save'];
    context.btnSaveRebuild = elements['btn-save-rebuild']; context.btnCancelEdit = elements['btn-cancel-edit'];
    context.btnRebuildMemory = elements['btn-rebuild-memory'];
    // 定位卡片的元素引用（app.js 里是 const，沙箱里按名字读取）
    context.chapterIssueContext = elements['chapter-issue-context'];
    context.chapterIssueTitle = elements['chapter-issue-title'];
    context.chapterIssueState = elements['chapter-issue-state'];
    context.chapterIssueDescription = elements['chapter-issue-description'];
    context.chapterIssueEvidence = elements['chapter-issue-evidence'];
    context.btnLocatePrev = elements['btn-locate-prev'];
    context.btnLocateNext = elements['btn-locate-next'];
    context.btnLocateRetry = elements['btn-locate-retry'];
    context.btnLocateEdit = elements['btn-locate-edit'];
    context.btnLocateClose = elements['btn-locate-close'];
    context.loadChapter = () => Promise.resolve(true);
    return {context, elements, requests, toasts, workspace};
}

test('端到端：点「定位正文」切到正文页、建立定位并标黄证据', async () => {
    const content = '开场铺垫。甲承认自己拿走了信。后面继续。';
    const h = locateHarness(content);
    // 停在第 2 章：走「已在本章」路径，直接重画高亮，不必再发请求
    h.context.currentChapterNo = 2;
    h.elements['chapter-view'].classList.remove('hidden');
    const ok = h.context.navigation.openChapterAtEvidence(2, {evidence: '甲承认自己拿走了信。', description: '甲'});
    assert.equal(ok, true, '合法跳转应返回 true');
    const state = h.context.navigation.state();
    assert.ok(state, '必须建立定位上下文');
    assert.equal(state.chapterNo, 2);
    assert.equal(state.evidence, '甲承认自己拿走了信。');
    assert.equal(state.tier, 'EXACT', '证据就在正文里，必须判精确命中');
    assert.equal(state.ranges.length, 1);
    assert.equal(h.elements['chapter-issue-context'].classList.contains('hidden'), false, '定位卡片必须显示');
    assert.match(h.elements['chapter-issue-state'].textContent, /已精确定位/, '命中要如实报档位');
    assert.equal(h.elements['chapter-issue-description'].textContent, '甲');
    // 标黄后正文文字必须一字不差——保存链路读的就是它
    assert.equal(h.elements['chapter-content-readonly'].textContent, content);
});

test('端到端：证据不在正文里时卡片如实写「未定位」，不假装成功', async () => {
    const h = locateHarness('这一章里没有那句证据。');
    h.context.currentChapterNo = 2;
    h.elements['chapter-view'].classList.remove('hidden');
    h.context.navigation.openChapterAtEvidence(2, {evidence: '完全不存在的句子。', description: '甲'});
    const state = h.context.navigation.state();
    assert.equal(state.tier, 'MISSING', '找不到必须报 MISSING');
    assert.equal(state.ranges.length, 0, 'MISSING 不得产生高亮区间');
    assert.match(h.elements['chapter-issue-state'].textContent, /未能.*定位/, '界面必须明确写找不到');
    assert.match(h.elements['chapter-issue-state'].textContent, /正文可能已被修改/, '要给出可能原因');
    assert.equal(h.elements['btn-locate-prev'].disabled, true);
    assert.equal(h.elements['btn-locate-next'].disabled, true);
    assert.equal(h.elements['btn-locate-retry'].disabled, false, '找不到时仍允许重新定位');
    assert.equal(h.elements['chapter-content-readonly'].textContent, '这一章里没有那句证据。', '找不到也不得改动正文');
});

test('端到端：章号不在目录里直接拒绝，不发请求', () => {
    const h = locateHarness('任意正文');
    assert.equal(h.context.navigation.openChapterAtEvidence(99, {evidence: '任意'}), false);
    assert.equal(h.requests.length, 0, '目录里没有的章号不得发请求');
    assert.match(h.toasts.join(), /不在当前目录里/);
    assert.equal(h.context.navigation.state(), null, '被拒绝时不能留下半成品定位上下文');
});

test('端到端：保存中拒绝定位，不切章', () => {
    const h = locateHarness('任意正文');
    h.context.chapterSaving = true;
    assert.equal(h.context.navigation.openChapterAtEvidence(2, {evidence: '任意'}), false);
    assert.equal(h.context.navigation.state(), null);
    assert.match(h.toasts.join(), /保存或记忆重建中/);
});
