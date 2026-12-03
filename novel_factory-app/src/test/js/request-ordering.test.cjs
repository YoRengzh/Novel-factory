'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const app = fs.readFileSync(path.join(__dirname, '../../main/resources/static/app.js'), 'utf8');

function loadFunctions(context, ...names) {
    const source = names.map(name => {
        const start = app.indexOf('    function ' + name + '(');
        assert.ok(start >= 0, name);
        return app.slice(start, app.indexOf('\n    }', start) + 6);
    });
    return vm.runInNewContext(source.join('\n') + '\n({' + names.join(',') + '})', context);
}
const flush = () => new Promise(resolve => setImmediate(resolve));
const noop = () => {};

function editorElement() {
    return { value: '', classList: { add: noop, remove: noop, toggle: noop },
        scrollIntoView: noop, setAttribute: noop };
}

test('迟到的资料或文风读取不会覆盖当前内容，等待读取时禁止保存', async () => {
    const pending = new Map(), writes = [];
    const context = {
        referenceEditorVersion: 0, styleEditorVersion: 0, GENRE_LABELS: {},
        referenceEditorDiv: editorElement(), inputReferenceName: editorElement(),
        referenceContentEl: editorElement(), btnSaveReference: editorElement(),
        styleEditorDiv: editorElement(), styleEditorTitle: editorElement(), styleContentEl: editorElement(),
        btnSaveStyle: editorElement(), btnResetStyle: editorElement(),
        loadUserReferences: noop, referenceStatus: noop, styleStatus: noop, showToast: noop,
        fetchJson(url, options) {
            if (options) {
                writes.push({ url, content: JSON.parse(options.body).content });
                return Promise.resolve();
            }
            return new Promise(resolve => pending.set(url, resolve));
        }
    };
    const api = loadFunctions(context, 'openReferenceEditor', 'saveReference', 'closeReferenceEditor', 'openStyleEditor');
    for (const key of ['references', 'styles']) {
        const reference = key === 'references';
        const open = reference ? api.openReferenceEditor : api.openStyleEditor;
        const input = reference ? context.referenceContentEl : context.styleContentEl;
        const save = reference ? context.btnSaveReference : context.btnSaveStyle;
        open('a');
        open('b');
        assert.equal(input.disabled, true);
        assert.equal(save.disabled, true);
        const url = '/api/assets/' + key + '/';
        pending.get(url + 'b')({ content: 'B' });
        await flush();
        pending.get(url + 'a')({ content: 'A' });
        await flush();
        assert.equal(input.value, 'B');
        assert.equal(save.disabled, false);
        if (reference) api.saveReference();
    }
    assert.deepEqual(writes, [{ url: '/api/assets/references/b', content: 'B' }]);
});

test('生成状态请求串行，旧作业的终态不会终止新作业的轮询', async () => {
    const polls = [], rendered = [];
    const context = {
        currentJobId: 'old', pendingJobPoll: null, pollTimer: 1, pollFailures: 0,
        btnSubmit: editorElement(), btnCancel: editorElement(), clearInterval: noop, AbortSignal,
        isTerminal: status => status === 'COMPLETED', loadStoryOptions: noop,
        clearSavedJobId: () => { throw new Error('旧作业不应清理新作业的记录'); },
        renderJobStatus: job => rendered.push(job.jobId),
        fetchJson: url => new Promise(resolve => polls.push({ url, resolve }))
    };
    const { pollStatus } = loadFunctions(context, 'pollStatus', 'stopPolling');
    pollStatus();
    pollStatus();
    assert.equal(polls.length, 1);
    context.currentJobId = 'new';
    pollStatus();
    polls[0].resolve({ jobId: 'old', status: 'COMPLETED' });
    await flush();
    assert.equal(context.pollTimer, 1);
    assert.equal(context.pendingJobPoll.jobId, 'new');
    polls[1].resolve({ jobId: 'new', status: 'RUNNING' });
    await flush();
    assert.deepEqual(rendered, ['new']);
});

test('状态查询超时后清除在途请求并能恢复', async () => {
    const deadlines = [], rendered = [];
    let calls = 0;
    const context = {
        currentJobId: 'job', pendingJobPoll: null, pollFailures: 0,
        AbortSignal: { timeout() {
            const controller = new AbortController();
            deadlines.push(controller);
            return controller.signal;
        } },
        isTerminal: () => false,
        renderJobStatus: job => rendered.push(job.status),
        fetchJson(url, { signal }) {
            if (++calls === 2) return Promise.resolve({ status: 'RUNNING' });
            return new Promise((resolve, reject) => {
                signal.addEventListener('abort', () => reject(signal.reason), { once: true });
            });
        }
    };
    const { pollStatus } = loadFunctions(context, 'pollStatus');
    pollStatus();
    deadlines[0].abort();
    await flush();
    assert.equal(context.pendingJobPoll, null);
    assert.equal(context.pollFailures, 1);
    pollStatus();
    await flush();
    assert.deepEqual(rendered, ['RUNNING']);
    assert.equal(context.pollFailures, 0);
});

test('采用润色时只替换实际选中的第二处同文', () => {
    const text = '同一段原文';
    const second = {};
    const root = { textContent: text + '\n\n' + text, contains: node => node === second };
    const range = {
        startContainer: second,
        endContainer: second,
        startOffset: 0,
        toString: () => text,
        cloneRange: () => ({
            selectNodeContents(node) { assert.equal(node, root); },
            setEnd(node, offset) { assert.equal(node, second); assert.equal(offset, 0); },
            toString: () => text + '\n\n'
        })
    };
    const context = { contentReadonly: root, contentEdit: null, segmentResult: { editedText: '新文字' },
        invalidateChapterLocate: noop, closeSegmentDialog() { context.segmentResult = null; },
        markChapterDirty: noop, showToast: noop };
    const api = loadFunctions(context, 'chapterSegmentAtRange', 'applySegmentResult');
    const selected = api.chapterSegmentAtRange(root, range);
    context.segmentSelection = { ...selected, end: selected.start + selected.text.length };
    api.applySegmentResult();
    assert.equal(root.textContent, text + '\n\n新文字');
});
