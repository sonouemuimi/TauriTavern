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
    assert.match(jsBridge, /@JavascriptInterface[\s\S]*fun triggerTestNotification\(delaySeconds: Int\)/);

    assert.match(mainActivity, /WebSettings\.MIXED_CONTENT_ALWAYS_ALLOW/);
    assert.match(mainActivity, /setRendererPriorityPolicy\(WebView\.RENDERER_PRIORITY_IMPORTANT,\s*false\)/);
    assert.match(mainActivity, /override fun onActionModeStarted\(/);
    assert.match(mainActivity, /https:\/\/www\.zdic\.net\/hans\//);
});
