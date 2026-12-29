// @ts-check

/**
 * @typedef {{
 *   call: (methodName: string, ...args: any[]) => boolean;
 *   get: (methodName: string, ...args: any[]) => any;
 *   has: (methodName: string) => boolean;
 * }} NativeGenerationBridge
 */

/**
 * @param {{
 *   bridge: NativeGenerationBridge;
 * }} deps
 */
export function createGenerationStatusBridge({ bridge }) {
    /** @type {boolean | null} */
    let liveUpdatesSupported = null;
    /** @type {boolean | null} */
    let nativeCompletionSupported = null;

    function supportsLiveUpdates() {
        if (liveUpdatesSupported === null) {
            liveUpdatesSupported = bridge.get('supportsLiveUpdates') === true;
        }

        return liveUpdatesSupported;
    }

    function supportsProgressUpdates() {
        return supportsLiveUpdates()
            && (bridge.has('onGenerationProgressForMode') || bridge.has('onGenerationProgress'));
    }

    function handlesCompletion() {
        if (nativeCompletionSupported === null) {
            nativeCompletionSupported = bridge.has('supportsNativeCompletion')
                && bridge.get('supportsNativeCompletion') === true;
        }

        return nativeCompletionSupported;
    }

    return {
        supportsProgressUpdates,
        /**
         * @param {number} outputTokens
         * @param {{ isMainGeneration?: boolean | undefined }} [options]
         */
        reportProgress(outputTokens, options = {}) {
            if (!supportsProgressUpdates()) {
                return false;
            }

            if (
                typeof options.isMainGeneration === 'boolean'
                && bridge.has('onGenerationProgressForMode')
            ) {
                return bridge.call('onGenerationProgressForMode', outputTokens, options.isMainGeneration);
            }

            return bridge.call('onGenerationProgress', outputTokens);
        },
        handlesCompletion,
    };
}
