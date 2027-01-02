// @ts-check

/**
 * @param {() => void} listener
 * @returns {() => void}
 */
function defaultSubscribeVisibilityChange(listener) {
    /** @type {Array<() => void>} */
    const unsubscribers = [];
    if (typeof document !== 'undefined' && typeof document.addEventListener === 'function') {
        document.addEventListener('visibilitychange', listener);
        unsubscribers.push(() => document.removeEventListener('visibilitychange', listener));
    }
    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('blur', listener);
        unsubscribers.push(() => window.removeEventListener('blur', listener));
    }
    return () => {
        for (const unsubscribe of unsubscribers) {
            unsubscribe();
        }
    };
}

/**
 * @param {{
 *   enabled: boolean;
 *   isMainGeneration: boolean;
 *   chunkText: (data: string) => string;
 *   statusBridge: {
 *     supportsProgressUpdates: () => boolean;
 *     reportProgress: (outputTokens: number, options?: { isMainGeneration?: boolean | undefined }) => boolean;
 *   };
 *   shouldReport: () => boolean;
 *   estimateTokenCount: (text: string) => number;
 *   progressThrottleMs: number;
 *   progressMinCharsDelta: number;
 * }} deps
 */
function createStreamProgressReporter({
    enabled,
    isMainGeneration,
    chunkText,
    statusBridge,
    shouldReport,
    estimateTokenCount,
    progressThrottleMs,
    progressMinCharsDelta,
}) {
    if (!enabled || !statusBridge.supportsProgressUpdates()) {
        return {
            reportStreamChunk() {
                // no-op
            },
            flushProgress() {
                // no-op
            },
        };
    }

    /** @type {string[]} */
    const outputChunks = [];
    let outputChars = 0;
    let lastTokenCount = 0;
    let lastTokenCharCount = 0;
    let lastTokenReportAt = 0;

    /** @param {{ force?: boolean | undefined }} [options] */
    function flushProgress({ force = false } = {}) {
        if (!shouldReport() || outputChars === 0) {
            return;
        }

        const now = Date.now();
        if (!force) {
            const shouldCompute = now - lastTokenReportAt >= progressThrottleMs
                && outputChars - lastTokenCharCount >= progressMinCharsDelta;

            if (!shouldCompute) {
                return;
            }
        } else if (outputChars === lastTokenCharCount && lastTokenCount > 0) {
            return;
        }

        lastTokenReportAt = now;
        const charCountAtRequest = outputChars;
        const textSnapshot = outputChunks.join('');
        outputChunks.length = 0;
        outputChunks.push(textSnapshot);

        const normalized = estimateTokenCount(textSnapshot);
        lastTokenCharCount = charCountAtRequest;

        if (normalized === lastTokenCount) {
            return;
        }

        lastTokenCount = normalized;
        statusBridge.reportProgress(normalized, { isMainGeneration });
    }

    return {
        /** @param {string} data */
        reportStreamChunk(data) {
            try {
                const text = chunkText(data);
                if (!text) {
                    return;
                }

                // Always accumulate streamed output even while in the foreground so switching
                // to the background mid-generation reports the true running token total instead
                // of starting from zero.
                outputChunks.push(text);
                outputChars += text.length;

                flushProgress();
            } catch {
                // Ignore non-JSON chunks (for example keep-alives).
            }
        },
        flushProgress,
    };
}

/**
 * @param {{
 *   notificationService: {
 *     prepareForGeneration: () => Promise<boolean>;
 *     notifyIfAllowed: (params: { title: string; body: string }) => Promise<void>;
 *   };
 *   statusBridge: {
 *     supportsProgressUpdates: () => boolean;
 *     reportProgress: (outputTokens: number, options?: { isMainGeneration?: boolean | undefined }) => boolean;
 *     handlesCompletion: () => boolean;
 *   };
 *   shouldNotifyCompletion: () => boolean;
 *   getNotificationTexts: () => {
 *     successTitle: string;
 *     successBody: string;
 *     failureTitle: string;
 *     failureBody: string;
 *   };
 *   normalizeFailureNotificationBody: (errorMessage: string) => string;
 *   estimateTokenCount: (text: string) => number;
 *   progressThrottleMs: number;
 *   progressMinCharsDelta: number;
 *   subscribeVisibilityChange?: ((listener: () => void) => () => void) | undefined;
 * }} deps
 */
export function createGenerationLifecycleService({
    notificationService,
    statusBridge,
    shouldNotifyCompletion,
    getNotificationTexts,
    normalizeFailureNotificationBody,
    estimateTokenCount,
    progressThrottleMs,
    progressMinCharsDelta,
    subscribeVisibilityChange = defaultSubscribeVisibilityChange,
}) {
    let activeCount = 0;

    /**
     * @param {{
     *   success: boolean;
     *   errorMessage: string;
     *   notifyFailure: boolean;
     * }} params
     */
    function buildCompletionNotification({
        success,
        errorMessage,
        notifyFailure,
    }) {
        if (!success && !notifyFailure) {
            return null;
        }

        const texts = getNotificationTexts();
        if (success) {
            return {
                title: texts.successTitle,
                body: texts.successBody,
            };
        }

        return {
            title: texts.failureTitle,
            body: normalizeFailureNotificationBody(errorMessage) || texts.failureBody,
        };
    }

    return {
        /**
         * `chunkText` reads the output text of one stream event in the caller's response format.
         * @param {{
         *   quiet: boolean;
         *   isMainGeneration?: boolean | undefined;
         *   chunkText: (data: string) => string;
         * }} params
         */
        createLifecycle({ quiet, isMainGeneration = !quiet, chunkText }) {
            let active = false;
            let canReportProgress = quiet;
            /** @type {(() => void) | null} */
            let unsubscribeVisibility = null;
            const progressReporter = createStreamProgressReporter({
                enabled: true,
                isMainGeneration,
                chunkText,
                statusBridge,
                shouldReport: () => active && canReportProgress && shouldNotifyCompletion(),
                estimateTokenCount,
                progressThrottleMs,
                progressMinCharsDelta,
            });

            return {
                begin() {
                    if (active) {
                        return;
                    }

                    active = true;
                    activeCount += 1;
                    unsubscribeVisibility = subscribeVisibilityChange(() => {
                        progressReporter.flushProgress({ force: true });
                    });

                    if (!quiet) {
                        void notificationService.prepareForGeneration()
                            .then((allowed) => {
                                canReportProgress = allowed;
                                if (allowed && active) {
                                    progressReporter.flushProgress({ force: true });
                                }
                            })
                            .catch((error) => {
                                console.error('Failed to prepare notification permission:', error);
                                canReportProgress = false;
                            });
                    }
                },

                /**
                 * @param {{
                 *   success?: boolean | undefined;
                 *   errorMessage?: string | undefined;
                 *   notifyFailure?: boolean | undefined;
                 * }} [params]
                 */
                finish({ success = false, errorMessage = '', notifyFailure = true } = {}) {
                    if (!active) {
                        return;
                    }

                    active = false;
                    activeCount -= 1;
                    unsubscribeVisibility?.();
                    unsubscribeVisibility = null;

                    if (activeCount !== 0) {
                        return;
                    }

                    const shouldNotify = !quiet && shouldNotifyCompletion();
                    const handledByNative = statusBridge.handlesCompletion();

                    if (!handledByNative && shouldNotify) {
                        const notification = buildCompletionNotification({
                            success,
                            errorMessage,
                            notifyFailure,
                        });
                        if (notification) {
                            void notificationService.notifyIfAllowed(notification)
                                .catch((error) => {
                                    console.error('Failed to show generation completion notification:', error);
                                });
                        }
                    }
                },

                /** @param {string} data */
                reportStreamChunk(data) {
                    progressReporter.reportStreamChunk(data);
                },
            };
        },
    };
}
