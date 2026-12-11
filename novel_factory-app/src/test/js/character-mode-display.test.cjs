'use strict';

// 续写时人物模式下拉只做展示：本回归锁住"不能回落到 OFF"这条契约。
// 背景：下拉在续写时被禁用且不提交，若显示逻辑不把本书真实模式填回去，
// 页面刷新后必然停在第一项 OFF，用户会以为书被改成 OFF 且改不回来。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const staticRoot = path.resolve(__dirname, '../../main/resources/static');
const app = fs.readFileSync(path.join(staticRoot, 'app.js'), 'utf8');
const html = fs.readFileSync(path.join(staticRoot, 'index.html'), 'utf8');

function functionSource(name) {
    const start = app.indexOf('    function ' + name + '(');
    const end = app.indexOf('\n    }', start) + 6;
    assert.ok(start >= 0 && end > start, 'app.js 必须存在函数：' + name);
    return app.slice(start, end);
}

function harness({selectedStory = '', newStoryDepthMode = 'OFF', fetchJson} = {}) {
    const elements = {
        characterDepthMode: {value: 'OFF', disabled: false},
        'generate-character-mode-hint': {textContent: ''}
    };
    const context = vm.createContext({
        resumeSelect: {value: selectedStory},
        newStoryDepthMode,
        fetchJson,
        resumeRequest: 0,
        generateFormRevision: 0,
        hasCheatMechanismInput: null,
        applyFormValues: () => 0,
        renderResumeHint: () => {},
        document: {getElementById: id => elements[id] || null}
    });
    vm.runInContext(functionSource('syncGenerateCharacterMode') + '\n' + functionSource('loadResume'), context);
    return {
        sync: context.syncGenerateCharacterMode,
        loadResume: context.loadResume,
        resumeSelect: context.resumeSelect,
        input: elements.characterDepthMode,
        hint: elements['generate-character-mode-hint']
    };
}

test('续写时下拉显示本书真实模式，而不是停在下拉第一项 OFF', () => {
    const h = harness({selectedStory: 'book-a'});
    h.sync('APPLY');

    assert.equal(h.input.value, 'APPLY', '必须显示本书真正生效的模式');
    assert.equal(h.input.disabled, true, '续写时该控件不可编辑');
    assert.match(h.hint.textContent, /APPLY/);
    assert.doesNotMatch(h.hint.textContent, /^OFF/, '提示语不能把本书说成 OFF');
});

test('本书模式读不出来时显示未知占位，不用 OFF 冒充已关闭', () => {
    for (const mode of [null, undefined, '', 'UNKNOWN']) {
        const h = harness({selectedStory: 'book-a'});
        h.sync(mode);

        assert.equal(h.input.value, '', '读不到就选未知占位项，不能落回 OFF');
        assert.match(h.hint.textContent, /未知/);
        assert.doesNotMatch(h.hint.textContent, /OFF/, '未知与"明确关闭"必须能区分开');
    }
});

test('接口返回未知模式后退出读取中状态', async () => {
    let resolveResume;
    const response = new Promise(resolve => { resolveResume = resolve; });
    const h = harness({selectedStory: 'book-a', fetchJson: () => response});
    const pending = h.loadResume('book-a');

    assert.match(h.hint.textContent, /正在读取/);
    resolveResume({characterDepthMode: null});

    assert.equal(await pending, true);
    assert.equal(h.input.value, '');
    assert.match(h.hint.textContent, /未知/);
    assert.doesNotMatch(h.hint.textContent, /正在读取/);
});

test('读取失败退出等待，旧请求失败不会覆盖新选书目的模式', async () => {
    let rejectOld;
    const oldResponse = new Promise((_, reject) => { rejectOld = reject; });
    const h = harness({
        selectedStory: 'book-a',
        fetchJson: url => url.includes('book-a') ? oldResponse : Promise.resolve({characterDepthMode: 'OBSERVE'})
    });
    const old = h.loadResume('book-a');

    h.resumeSelect.value = 'book-b';
    assert.equal(await h.loadResume('book-b'), true);
    rejectOld(new Error('读取失败'));
    assert.equal(await old, false);
    assert.equal(h.input.value, 'OBSERVE');

    h.resumeSelect.value = 'book-a';
    assert.equal(await h.loadResume('book-a'), false);
    assert.equal(h.input.value, '');
    assert.match(h.hint.textContent, /未知/);
});

test('切回新建故事时恢复可编辑并保留用户为新书选过的模式', () => {
    const h = harness({selectedStory: '', newStoryDepthMode: 'OBSERVE'});
    h.sync();

    assert.equal(h.input.disabled, false, '新建故事必须可编辑');
    assert.equal(h.input.value, 'OBSERVE', '不能被续写的展示逻辑冲成 OFF');
    assert.match(h.hint.textContent, /新书默认 OFF/);
});

test('index.html 提供未知占位选项，且它不会被当成新书选项提交', () => {
    const select = /<select id="characterDepthMode"[^>]*>([\s\S]*?)<\/select>/.exec(html);
    assert.ok(select, 'index.html 必须有 characterDepthMode 下拉');
    const options = [...select[1].matchAll(/<option value="([^"]*)"([^>]*)>/g)].map(m => ({value: m[1], attrs: m[2]}));

    assert.deepEqual(options.filter(o => o.value !== '').map(o => o.value), ['OFF', 'OBSERVE', 'APPLY'],
        '可提交的取值只能是这三种');
    const unknown = options.find(o => o.value === '');
    assert.ok(unknown, '必须有 value="" 的未知占位项');
    assert.match(unknown.attrs, /disabled/, '未知项不能被用户主动选中');
});
