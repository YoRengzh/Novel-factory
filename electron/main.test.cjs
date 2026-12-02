const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { EventEmitter } = require('node:events');

const source = fs.readFileSync(path.join(__dirname, 'main.js'), 'utf8');
const flush = () => new Promise(resolve => setImmediate(resolve));

function fakeProcess(pid = 123) {
    const proc = new EventEmitter();
    Object.assign(proc, { pid, exitCode: null, signalCode: null,
        stdout: new EventEmitter(), stderr: new EventEmitter() });
    return proc;
}

function harness() {
    const window = new EventEmitter(), webContents = new EventEmitter();
    const spawns = [], killers = [], dialogs = [], quits = [], timers = [];
    const appEmitter = new EventEmitter();
    Object.assign(appEmitter, {
        isPackaged: false,
        requestSingleInstanceLock: () => true,
        getPath: () => 'unused',
        whenReady: () => Promise.resolve(),
        quit: () => { quits.push(true); appEmitter.emit('before-quit', { preventDefault() {} }); }
    });
    Object.assign(window, {
        isMinimized: () => false, restore() {}, focus() {}, show() {}, isDestroyed: () => false,
        loadURL() {}, once: window.once.bind(window), on: window.on.bind(window)
    });
    Object.assign(webContents, {
        send() {}, mainFrame: {}, loadURL() {}, setWindowOpenHandler() {},
        once: webContents.once.bind(webContents), on: webContents.on.bind(webContents)
    });
    window.webContents = webContents;
    window.setWindowOpenHandler = () => {};
    const electron = {
        app: appEmitter, BrowserWindow: Object.assign(function () { return window; }, { getAllWindows: () => [window] }),
        dialog: { showErrorBox: (title, message) => dialogs.push({ title, message }) },
        ipcMain: { handle() {} }, shell: { openExternal() {} }
    };
    const context = {
        require: id => {
            if (id === 'electron') return electron;
            if (id === 'child_process') return { spawn: (...args) => {
                const killer = fakeProcess();
                spawns.push(args); killers.push(killer);
                return killer;
            } };
            if (id === 'path') return path;
            if (id === 'net') return { Socket: class {
                setTimeout() {}
                once(type, fn) { (this.handlers ||= {})[type] = fn; return this; }
                connect() { if (this.handlers && this.handlers.connect) this.handlers.connect(); }
                destroy() {}
            } };
            throw new Error('Unexpected require: ' + id);
        },
        __dirname, console: { log() {}, error() {} }, process: { env: { NF_DEV: '1' }, resourcesPath: '' },
        setTimeout: callback => { timers.push(callback); return timers.length; }, clearTimeout() {}, URL
    };
    vm.runInNewContext(source, context, { filename: 'main.js' });
    return {
        inject(proc) { context.testProcess = proc; vm.runInContext('javaProc = testProcess', context); },
        emit(type) {
            const event = { prevented: false, preventDefault() { this.prevented = true; } };
            appEmitter.emit(type, event);
            return event;
        },
        close() {
            const event = { prevented: false, preventDefault() { this.prevented = true; } };
            window.emit('close', event);
            return event;
        },
        expireTimer() { if (timers.length) timers.shift()(); },
        spawns, killers, dialogs, quits
    };
}

function exit(proc) { proc.exitCode = 1; proc.emit('exit', 1); }

test('关闭中后端先退出时不吞退出；成功清理后只关闭一次', async () => {
    const h = harness(), child = fakeProcess();
    h.inject(child);
    await flush();
    assert.equal(h.emit('before-quit').prevented, true);
    assert.equal(h.spawns.length, 1);
    assert.equal(h.spawns[0][0], 'taskkill');
    assert.deepEqual(Array.from(h.spawns[0][1]), ['/PID', '123', '/T', '/F']);
    exit(child);
    assert.equal(h.emit('before-quit').prevented, true, '清理尚未确认，重复退出仍需被阻止');
    assert.equal(h.close().prevented, true);
    assert.equal(h.spawns.length, 1);
    h.killers[0].emit('close', 0);
    await flush();
    assert.equal(h.quits.length, 1);
    assert.equal(h.dialogs.length, 0, '正常关闭不得弹后端异常退出');
});

test('停止失败保留重试；后端已提前退出时失败放行壳退出', async () => {
    const h = harness(), child = fakeProcess();
    h.inject(child);
    h.emit('before-quit');
    h.expireTimer();
    await flush();
    assert.equal(h.quits.length, 0);
    assert.equal(h.dialogs.length, 1);
    h.emit('before-quit');
    assert.equal(h.spawns.length, 2, '失败后可以重试递归清理');

    exit(child);
    h.killers[1].emit('error', new Error('taskkill unavailable'));
    await flush();
    assert.equal(h.quits.length, 1, '后端已退出时不得因停止工具失败留下壳进程');
    assert.equal(h.dialogs.length, 1, '后端已退出放行时不得弹出“后端尚未关闭”误导弹窗');
});

test('终止工具先返回而子进程尚未退出时不提前完成关闭', async () => {
    const h = harness(), child = fakeProcess();
    h.inject(child);
    h.emit('before-quit');
    h.killers[0].emit('close', 0);
    await flush();
    assert.equal(h.quits.length, 0);
    exit(child);
    await flush();
    assert.equal(h.quits.length, 1);
});
