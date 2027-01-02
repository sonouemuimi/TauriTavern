import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { createGenerationLifecycleService } from '../src/tauri/main/services/ai/generation-lifecycle-service.js';
import { createGenerationStatusBridge } from '../src/tauri/main/services/ai/generation-status-bridge.js';
import { createInterceptors, shouldProtectExternalFetch } from '../src/tauri/main/interceptors.js';

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const ANDROID_MAIN_ROOT = path.join(
    REPO_ROOT,
    'src-tauri',
    'crates',
    'tauritavern',
    'gen',
    'android',
    'app',
    'src',
    'main',
);
const ANDROID_KOTLIN_ROOT = path.join(ANDROID_MAIN_ROOT, 'java', 'com', 'tauritavern', 'client');

test('Android native completion is independent from live progress updates', () => {
    const calls = [];
    const bridge = {
        has(methodName) {
            return ['supportsLiveUpdates', 'supportsNativeCompletion'].includes(methodName);
        },
        get(methodName) {
            if (methodName === 'supportsLiveUpdates') {
                return false;
            }
            if (methodName === 'supportsNativeCompletion') {
                return true;
            }
            throw new Error(`Unexpected get: ${methodName}`);
        },
        call(methodName, ...args) {
            calls.push([methodName, ...args]);
            return true;
        },
    };

    const statusBridge = createGenerationStatusBridge({ bridge });

    assert.equal(statusBridge.supportsProgressUpdates(), false);
    assert.equal(statusBridge.handlesCompletion(), true);
    assert.deepEqual(calls, []);
});
test('completion notifications never delay generation completion', async () => {
    let markNotificationStarted;
    let releaseNotification;
    const notificationStarted = new Promise((resolve) => {
        markNotificationStarted = resolve;
    });
    const notificationBlocked = new Promise((resolve) => {
        releaseNotification = resolve;
    });
    const service = createGenerationLifecycleService({
        notificationService: {
            prepareForGeneration: async () => true,
            notifyIfAllowed: async () => {
                markNotificationStarted();
                await notificationBlocked;
            },
        },
        statusBridge: {
            supportsProgressUpdates: () => false,
            reportProgress: () => false,
            handlesCompletion: () => false,
        },
        shouldNotifyCompletion: () => true,
        getNotificationTexts: () => ({
            successTitle: 'done',
            successBody: 'done',
            failureTitle: 'failed',
            failureBody: 'failed',
        }),
        normalizeFailureNotificationBody: (message) => message,
        estimateTokenCount: () => 0,
        progressThrottleMs: 1,
        progressMinCharsDelta: 1,
    });
    const lifecycle = service.createLifecycle({ quiet: false, chunkText: () => '' });
    lifecycle.begin();

    const completion = lifecycle.finish({ success: true });
    let completed = false;
    Promise.resolve(completion).then(() => { completed = true; });

    try {
        await notificationStarted;
        await Promise.resolve();
        assert.equal(completed, true);
    } finally {
        releaseNotification();
    }
});

test('external cross-origin AI/image POST fetch requests acquire and release quiet background leases', async () => {
    const protectedUrls = [
        'https://image.novelai.net/ai/generate-image',
        'https://image.novelai.net/ai/encode-vibe',
        'http://192.168.1.10:8188/prompt',
        'https://api.example.com/v1/chat/completions',
        'https://api.example.com/v1/messages',
        'https://api.example.com/v1/images/generations',
        'http://127.0.0.1:7860/sdapi/v1/txt2img',
        'https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:generateContent',
        'https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent',
    ];

    for (const url of protectedUrls) {
        assert.equal(
            shouldProtectExternalFetch(new URL(url), url, { method: 'POST' }, 'http://tauri.localhost'),
            true,
            `expected POST ${url} to be protected`,
        );
        assert.equal(
            shouldProtectExternalFetch(new URL(url), url, { method: 'GET' }, 'http://tauri.localhost'),
            false,
            `expected GET ${url} not to be protected`,
        );
    }

    assert.equal(
        shouldProtectExternalFetch(
            new URL('http://tauri.localhost/v1/chat/completions'),
            '/v1/chat/completions',
            { method: 'POST' },
            'http://tauri.localhost',
        ),
        false,
        'same-origin POST requests are routed directly and should not trigger external lease wrapper',
    );

    const events = [];
    const fakeWindow = {
        location: { href: 'http://tauri.localhost/', origin: 'http://tauri.localhost' },
        fetch: async (input) => {
            events.push(`delegate:${input}`);
            return new Response('ok', { status: 200 });
        },
    };
    const previousWindow = globalThis.window;
    globalThis.window = fakeWindow;
    try {
        const interceptors = createInterceptors({
            originalFetch: fakeWindow.fetch,
            canHandleRequest: () => false,
            toUrl: (input, base) => new URL(String(input), base),
            routeRequest: () => {
                throw new Error('should not route external request');
            },
            protectExternalRequest: async (url, run) => {
                events.push(`begin:${url.pathname}`);
                try {
                    return await run();
                } finally {
                    events.push(`end:${url.pathname}`);
                }
            },
        });
        interceptors.patchFetch(fakeWindow);

        await fakeWindow.fetch('https://image.novelai.net/ai/generate-image', { method: 'POST' });
        await fakeWindow.fetch('https://example.com/health', { method: 'GET' });
    } finally {
        globalThis.window = previousWindow;
    }

    assert.deepEqual(events, [
        'begin:/ai/generate-image',
        'delegate:https://image.novelai.net/ai/generate-image',
        'end:/ai/generate-image',
        'delegate:https://example.com/health',
    ]);
});

test('Android native foreground service, watch alert channel, test bridge, and selection search contracts stay intact', () => {
    const manifest = fs.readFileSync(path.join(ANDROID_MAIN_ROOT, 'AndroidManifest.xml'), 'utf8');
    const service = fs.readFileSync(path.join(ANDROID_KOTLIN_ROOT, 'AiGenerationForegroundService.kt'), 'utf8');
    const notifier = fs.readFileSync(path.join(ANDROID_KOTLIN_ROOT, 'AndroidAiGenerationNotifier.kt'), 'utf8');
    const plugin = fs.readFileSync(path.join(ANDROID_KOTLIN_ROOT, 'AiGenerationPlugin.kt'), 'utf8');
    const jsBridge = fs.readFileSync(path.join(ANDROID_KOTLIN_ROOT, 'AndroidAiGenerationJsBridge.kt'), 'utf8');
    const mainActivity = fs.readFileSync(path.join(ANDROID_KOTLIN_ROOT, 'MainActivity.kt'), 'utf8');

    assert.match(manifest, /android\.permission\.WAKE_LOCK/);
    assert.match(manifest, /android\.permission\.ACCESS_WIFI_STATE/);

    assert.match(service, /GRACE_PERIOD_MS\s*=\s*25_000L/);
    assert.match(service, /COMPLETION_DEBOUNCE_MS\s*=\s*2_500L/);
    assert.match(service, /PARTIAL_WAKE_LOCK/);
    assert.match(service, /WIFI_MODE_FULL_LOW_LATENCY/);
    assert.doesNotMatch(service, /setSmallIcon\(R\.mipmap\.ic_launcher\)/);
    assert.match(service, /setSmallIcon\(R\.drawable\.ic_launcher_foreground\)/);
    assert.match(service, /COMPLETION_ALERT_CHANNEL_ID/);
    assert.match(service, /CATEGORY_MESSAGE/);
    assert.match(service, /VISIBILITY_PUBLIC/);
    assert.match(service, /setOnlyAlertOnce\(false\)/);

    assert.match(notifier, /COMPLETION_ALERT_CHANNEL_ID\s*=\s*"tauritavern_ai_generation_completion_alert"/);
    assert.match(notifier, /NotificationManager\.IMPORTANCE_HIGH/);
    assert.match(notifier, /enableVibration\(true\)/);
    assert.match(notifier, /fun triggerTestNotification\(delaySeconds: Int\)/);

    assert.match(plugin, /finally\s*\{\s*invoke\.resolve\(\)\s*\}/);
    assert.match(plugin, /var characterName: String\? = null/);
    assert.match(jsBridge, /@JavascriptInterface[\s\S]*fun triggerTestNotification\(delaySeconds: Int\)/);
    assert.match(jsBridge, /@JavascriptInterface[\s\S]*fun onGenerationProgressForMode\(outputTokens: Long,\s*isMainGeneration: Boolean\)/);

    assert.match(mainActivity, /WebSettings\.MIXED_CONTENT_ALWAYS_ALLOW/);
    assert.match(mainActivity, /setRendererPriorityPolicy\(WebView\.RENDERER_PRIORITY_IMPORTANT,\s*false\)/);
    assert.match(mainActivity, /override fun onActionModeStarted\(/);
    assert.match(mainActivity, /https:\/\/www\.zdic\.net\/hans\//);

    const zhStrings = fs.readFileSync(path.join(ANDROID_MAIN_ROOT, 'res', 'values-zh-rCN', 'strings.xml'), 'utf8');
    assert.match(zhStrings, /name="notification_ai_live_title_with_char">AI生成中·%1\$s</);
    assert.match(zhStrings, /name="notification_ai_live_body_with_char">输出%1\$dToken</);
    assert.match(zhStrings, /name="notification_ai_done_title_with_char">%1\$s 回复已就绪</);
    assert.match(zhStrings, /name="notification_ai_live_title">AI 生成中</);
    assert.match(zhStrings, /name="notification_ai_live_body">已输出 Token：%1\$d</);

    const resumeCover = fs.readFileSync(path.join(ANDROID_KOTLIN_ROOT, 'AndroidWebViewResumeCover.kt'), 'utf8');
    assert.match(resumeCover, /PixelCopy\.request\(/);
    assert.match(resumeCover, /HandlerThread\(/);
    assert.match(resumeCover, /ImageView\.ScaleType\.MATRIX/);
    assert.match(resumeCover, /isClickable = false/);
    assert.match(resumeCover, /isFocusable = false/);
    assert.match(resumeCover, /IMPORTANT_FOR_ACCESSIBILITY_NO/);
    assert.match(resumeCover, /postVisualStateCallback\(/);
    assert.match(resumeCover, /SHORT_BACKGROUND_THRESHOLD_MS\s*=\s*2_000L/);
    assert.match(resumeCover, /TILE_RASTER_BUFFER_MS\s*=\s*170L/);
    assert.match(resumeCover, /HARD_MAX_COVER_MS\s*=\s*450L/);
    assert.match(resumeCover, /setImageDrawable\(null\)/);
    assert.doesNotMatch(mainActivity, /offscreenPreRaster/);
    assert.match(mainActivity, /webViewResumeCover\.onPause\(\)/);
    assert.match(mainActivity, /webViewResumeCover\.onStop\(\)/);
    assert.match(mainActivity, /webViewResumeCover\.onResume\(\)/);
    assert.match(mainActivity, /webViewResumeCover\.onDestroy\(\)/);
});

test('streaming progress reports main and quiet plugin generations with distinct mode flags without prompting on quiet tasks', async () => {
    const calls = [];
    let prepareCount = 0;
    const bridge = {
        has(methodName) {
            return ['supportsLiveUpdates', 'supportsNativeCompletion', 'onGenerationProgressForMode'].includes(methodName);
        },
        get(methodName) {
            return methodName === 'supportsLiveUpdates' || methodName === 'supportsNativeCompletion';
        },
        call(methodName, ...args) {
            calls.push([methodName, ...args]);
            return true;
        },
    };
    const statusBridge = createGenerationStatusBridge({ bridge });
    const service = createGenerationLifecycleService({
        notificationService: {
            prepareForGeneration: async () => {
                prepareCount += 1;
                return true;
            },
            notifyIfAllowed: async () => {},
        },
        statusBridge,
        shouldNotifyCompletion: () => true,
        getNotificationTexts: () => ({
            successTitle: 'done',
            successBody: 'done',
            failureTitle: 'failed',
            failureBody: 'failed',
        }),
        normalizeFailureNotificationBody: (message) => message,
        estimateTokenCount: (text) => text.length,
        progressThrottleMs: 0,
        progressMinCharsDelta: 1,
    });

    const quietPlugin = service.createLifecycle({
        quiet: true,
        isMainGeneration: false,
        chunkText: (data) => data,
    });
    quietPlugin.begin();
    quietPlugin.reportStreamChunk('plugin-text');
    quietPlugin.finish({ success: true });
    assert.equal(prepareCount, 0);

    const mainReply = service.createLifecycle({
        quiet: false,
        isMainGeneration: true,
        chunkText: (data) => data,
    });
    mainReply.begin();
    await Promise.resolve();
    mainReply.reportStreamChunk('main-reply-text');
    mainReply.finish({ success: true });
    assert.equal(prepareCount, 1);

    assert.deepEqual(calls, [
        ['onGenerationProgressForMode', 'plugin-text'.length, false],
        ['onGenerationProgressForMode', 'main-reply-text'.length, true],
    ]);
});

test('mid-stream switch to background reports cumulative tokens including foreground output', async () => {
    const calls = [];
    let inBackground = false;
    let visibilityListener = null;
    let unsubscribed = false;

    const bridge = {
        has(methodName) {
            return ['supportsLiveUpdates', 'supportsNativeCompletion', 'onGenerationProgressForMode'].includes(methodName);
        },
        get(methodName) {
            return methodName === 'supportsLiveUpdates' || methodName === 'supportsNativeCompletion';
        },
        call(methodName, ...args) {
            calls.push([methodName, ...args]);
            return true;
        },
    };
    const statusBridge = createGenerationStatusBridge({ bridge });
    const service = createGenerationLifecycleService({
        notificationService: {
            prepareForGeneration: async () => true,
            notifyIfAllowed: async () => {},
        },
        statusBridge,
        shouldNotifyCompletion: () => inBackground,
        getNotificationTexts: () => ({
            successTitle: 'done',
            successBody: 'done',
            failureTitle: 'failed',
            failureBody: 'failed',
        }),
        normalizeFailureNotificationBody: (message) => message,
        estimateTokenCount: (text) => text.length,
        progressThrottleMs: 1500,
        progressMinCharsDelta: 40,
        subscribeVisibilityChange: (listener) => {
            visibilityListener = listener;
            return () => {
                unsubscribed = true;
                visibilityListener = null;
            };
        },
    });

    const lifecycle = service.createLifecycle({
        quiet: false,
        isMainGeneration: true,
        chunkText: (data) => data,
    });
    lifecycle.begin();
    await Promise.resolve();

    // Stream text while in foreground: nothing should be reported yet, but chars must accumulate.
    lifecycle.reportStreamChunk('foreground-part-1-');
    lifecycle.reportStreamChunk('foreground-part-2');
    assert.deepEqual(calls, []);

    // Switch to background mid-stream: immediately reports full accumulated count, not 0.
    inBackground = true;
    assert.ok(typeof visibilityListener === 'function');
    visibilityListener();
    assert.deepEqual(calls, [
        ['onGenerationProgressForMode', 'foreground-part-1-foreground-part-2'.length, true],
    ]);

    // Subsequent chunks in background keep accumulating on top of foreground text.
    lifecycle.reportStreamChunk('x'.repeat(50));
    // Still throttled by 1500ms unless forced; simulate another visibility trigger with new text.
    visibilityListener();
    assert.deepEqual(calls, [
        ['onGenerationProgressForMode', 'foreground-part-1-foreground-part-2'.length, true],
        ['onGenerationProgressForMode', 'foreground-part-1-foreground-part-2'.length + 50, true],
    ]);

    lifecycle.finish({ success: true });
    assert.equal(unsubscribed, true);
});

test('TTFT waits for visible stream output instead of empty metadata frames', () => {
    const scriptJs = fs.readFileSync(path.join(REPO_ROOT, 'src', 'script.js'), 'utf8');
    const infoJs = fs.readFileSync(path.join(REPO_ROOT, 'src', 'scripts', 'message-generation-info.js'), 'utf8');
    assert.match(infoJs, /export function hasVisibleStreamToken\(/);
    assert.match(scriptJs, /this\.timeToFirstToken === null && hasVisibleStreamToken\(\{ text, swipes, toolCalls, state \}\)/);
});
