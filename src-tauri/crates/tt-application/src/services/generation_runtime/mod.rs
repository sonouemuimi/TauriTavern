use std::collections::HashMap;
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use serde_json::{Map, Value};
use tokio::sync::watch;
use tt_domain::errors::DomainError;
use tt_ports::generation_background::{
    GenerationBackgroundOutcome, GenerationBackgroundRuntime, GenerationNotice,
};
use tt_ports::generation_stream::{GenerationCancelReceiver, GenerationStreamSender};

use crate::dto::generation_stream_dto::GenerationStreamReadResultDto;
use crate::errors::ApplicationError;
use crate::services::request_cancellation::CancellationRegistry;
pub use crate::services::request_cancellation::RegisteredRequest;

mod background;
mod stream_session;

use self::background::GenerationBackgroundLease;
use self::stream_session::{StreamAppendOutcome, StreamSessionRegistry};

pub type InterruptCleanup = Pin<Box<dyn Future<Output = ()> + Send>>;

pub struct GenerationRuntime {
    background: Option<Arc<dyn GenerationBackgroundRuntime>>,
    notifications_enabled: AtomicBool,
    streams: StreamSessionRegistry,
    requests: CancellationRegistry,
    external_leases: Mutex<HashMap<String, GenerationBackgroundLease>>,
}

impl GenerationRuntime {
    pub fn new(
        background: Option<Arc<dyn GenerationBackgroundRuntime>>,
        notifications_enabled: bool,
    ) -> Self {
        Self {
            background,
            notifications_enabled: AtomicBool::new(notifications_enabled),
            streams: StreamSessionRegistry::default(),
            requests: CancellationRegistry::default(),
            external_leases: Mutex::new(HashMap::new()),
        }
    }

    pub fn notifications_enabled(&self) -> bool {
        self.notifications_enabled.load(Ordering::Relaxed)
    }

    pub fn set_notifications_enabled(&self, enabled: bool) {
        self.notifications_enabled.store(enabled, Ordering::Relaxed);
    }

    pub fn background_shows_progress_ui(&self) -> bool {
        self.background
            .as_ref()
            .is_some_and(|background| background.shows_progress_ui())
    }

    fn notice(&self, quiet: bool) -> GenerationNotice {
        match (self.notifications_enabled(), quiet) {
            (false, _) => GenerationNotice::Off,
            (true, true) => GenerationNotice::Quiet,
            (true, false) => GenerationNotice::Standard,
        }
    }

    fn notifies_completion(&self, quiet: bool) -> bool {
        self.notice(quiet) == GenerationNotice::Standard
    }

    pub fn register_request(
        &self,
        request_id: &str,
    ) -> Result<RegisteredRequest<'_>, ApplicationError> {
        self.requests.register(request_id)
    }

    pub async fn run_request<T>(
        &self,
        request: RegisteredRequest<'_>,
        quiet: bool,
        on_interrupt: Option<InterruptCleanup>,
        generation: impl Future<Output = Result<T, ApplicationError>>,
    ) -> Result<T, ApplicationError> {
        self.run_request_with_character(request, quiet, None, on_interrupt, generation)
            .await
    }

    pub async fn run_request_with_character<T>(
        &self,
        request: RegisteredRequest<'_>,
        quiet: bool,
        character_name: Option<&str>,
        on_interrupt: Option<InterruptCleanup>,
        generation: impl Future<Output = Result<T, ApplicationError>>,
    ) -> Result<T, ApplicationError> {
        if request.is_cancelled() {
            return Err(DomainError::generation_cancelled_by_user().into());
        }

        let background = GenerationBackgroundLease::start_with_label(
            self.background.as_ref(),
            request.id(),
            self.notice(quiet),
            if quiet { None } else { character_name },
        );
        let result = until_cancelled(generation, request.receiver()).await;
        drop(request);
        clean_up_if_interrupted(&result, on_interrupt).await;
        background.complete(background_outcome(&result), self.notifies_completion(quiet));
        result
    }

    pub fn cancel_request(&self, request_id: &str) -> bool {
        self.requests.cancel(request_id)
    }

    pub async fn run_quiet_background_task<T>(
        &self,
        task_id: &str,
        task: impl Future<Output = Result<T, ApplicationError>>,
    ) -> Result<T, ApplicationError> {
        let background =
            GenerationBackgroundLease::start(self.background.as_ref(), task_id, self.notice(true));
        let result = task.await;
        background.complete(background_outcome(&result), false);
        result
    }

    pub fn begin_quiet_background_lease(&self, lease_id: &str) {
        let lease =
            GenerationBackgroundLease::start(self.background.as_ref(), lease_id, self.notice(true));
        let previous = self
            .external_leases
            .lock()
            .expect("external generation background lease mutex poisoned")
            .insert(lease_id.to_string(), lease);
        if let Some(previous) = previous {
            previous.complete(GenerationBackgroundOutcome::Cancelled, false);
        }
    }

    pub fn end_quiet_background_lease(&self, lease_id: &str, succeeded: bool) {
        let lease = self
            .external_leases
            .lock()
            .expect("external generation background lease mutex poisoned")
            .remove(lease_id);
        if let Some(lease) = lease {
            let outcome = if succeeded {
                GenerationBackgroundOutcome::Succeeded
            } else {
                GenerationBackgroundOutcome::Failed { status_code: None }
            };
            lease.complete(outcome, false);
        }
    }
    /// `generate` sends the upstream stream events and returns when the upstream stream ends.
    pub async fn start_stream<F, Fut>(
        self: &Arc<Self>,
        stream_id: String,
        quiet: bool,
        on_interrupt: Option<InterruptCleanup>,
        generate: F,
    ) -> Result<(), ApplicationError>
    where
        F: FnOnce(GenerationStreamSender, GenerationCancelReceiver) -> Fut + Send + 'static,
        Fut: Future<Output = Result<(), ApplicationError>> + Send + 'static,
    {
        self.start_stream_with_character(stream_id, quiet, None, on_interrupt, generate)
            .await
    }

    pub async fn start_stream_with_character<F, Fut>(
        self: &Arc<Self>,
        stream_id: String,
        quiet: bool,
        character_name: Option<String>,
        on_interrupt: Option<InterruptCleanup>,
        generate: F,
    ) -> Result<(), ApplicationError>
    where
        F: FnOnce(GenerationStreamSender, GenerationCancelReceiver) -> Fut + Send + 'static,
        Fut: Future<Output = Result<(), ApplicationError>> + Send + 'static,
    {
        let cancel = self.streams.register(&stream_id).await?;
        let label = if quiet {
            None
        } else {
            character_name
                .as_deref()
                .map(str::trim)
                .filter(|name| !name.is_empty())
        };
        let background = GenerationBackgroundLease::start_with_label(
            self.background.as_ref(),
            &stream_id,
            self.notice(quiet),
            label,
        );
        let runtime = self.clone();
        tokio::spawn(async move {
            runtime
                .run_stream(stream_id, quiet, generate, cancel, background, on_interrupt)
                .await;
        });
        Ok(())
    }

    pub async fn read_stream(
        &self,
        stream_id: &str,
        after_seq: u64,
    ) -> Result<GenerationStreamReadResultDto, ApplicationError> {
        self.streams.read(stream_id, after_seq).await
    }

    pub async fn close_stream(&self, stream_id: &str) -> bool {
        self.streams.close(stream_id).await
    }

    async fn run_stream<F, Fut>(
        self: Arc<Self>,
        stream_id: String,
        quiet: bool,
        generate: F,
        mut lifecycle_cancel: watch::Receiver<bool>,
        mut background: GenerationBackgroundLease,
        on_interrupt: Option<InterruptCleanup>,
    ) where
        F: FnOnce(GenerationStreamSender, GenerationCancelReceiver) -> Fut,
        Fut: Future<Output = Result<(), ApplicationError>> + Send + 'static,
    {
        let (sender, mut receiver) = tokio::sync::mpsc::unbounded_channel::<String>();
        let (stop_provider, provider_cancel) = watch::channel(false);
        let generation_task = tokio::spawn(generate(sender, provider_cancel));
        let mut received_bytes = 0_u64;

        let result = loop {
            let chunk = tokio::select! {
                chunk = receiver.recv() => chunk,
                Ok(_) = lifecycle_cancel.wait_for(|cancelled| *cancelled) => {
                    generation_task.abort();
                    break Err(DomainError::generation_cancelled_by_user().into());
                }
            };
            let Some(chunk) = chunk else {
                break match generation_task.await {
                    Ok(result) => result,
                    Err(error) => Err(ApplicationError::InternalError(format!(
                        "Streaming task join failed: {error}"
                    ))),
                };
            };

            if chunk.is_empty() {
                continue;
            }

            received_bytes = received_bytes.saturating_add(chunk.len() as u64);
            background.report_progress(received_bytes);

            match self.streams.append(&stream_id, chunk).await {
                Ok(StreamAppendOutcome::Appended) => {}
                Ok(StreamAppendOutcome::ProviderDone) => {
                    finish_provider_after_done(&stream_id, stop_provider, generation_task).await;
                    break Ok(());
                }
                Ok(StreamAppendOutcome::SessionClosed) => {
                    generation_task.abort();
                    break Err(DomainError::generation_cancelled_by_user().into());
                }
                Err(error) => {
                    generation_task.abort();
                    break Err(error);
                }
            }
        };

        clean_up_if_interrupted(&result, on_interrupt).await;
        let outcome = background_outcome(&result);
        match result {
            Ok(()) => self.streams.finish(&stream_id).await,
            Err(error) => self.streams.fail(&stream_id, error).await,
        }
        background.complete(outcome, self.notifies_completion(quiet));
    }
}

pub(crate) fn is_quiet(payload: &Map<String, Value>) -> bool {
    payload
        .get("type")
        .and_then(Value::as_str)
        .is_some_and(|value| value.trim().eq_ignore_ascii_case("quiet"))
}

pub(crate) fn extract_main_character_name(payload: &Map<String, Value>) -> Option<String> {
    if is_quiet(payload) {
        return None;
    }
    payload
        .get("char_name")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|name| !name.is_empty())
        .map(str::to_string)
}

pub(crate) async fn until_cancelled<T>(
    generation: impl Future<Output = Result<T, ApplicationError>>,
    mut cancel: GenerationCancelReceiver,
) -> Result<T, ApplicationError> {
    tokio::select! {
        result = generation => result,
        Ok(_) = cancel.wait_for(|cancelled| *cancelled) => {
            Err(DomainError::generation_cancelled_by_user().into())
        }
    }
}

async fn clean_up_if_interrupted<T>(
    result: &Result<T, ApplicationError>,
    on_interrupt: Option<InterruptCleanup>,
) {
    if let (Err(ApplicationError::Cancelled(_)), Some(cleanup)) = (result, on_interrupt) {
        cleanup.await;
    }
}

async fn finish_provider_after_done(
    stream_id: &str,
    stop_provider: watch::Sender<bool>,
    generation_task: tokio::task::JoinHandle<Result<(), ApplicationError>>,
) {
    let _ = stop_provider.send(true);
    match generation_task.await {
        Ok(Ok(())) => {}
        Ok(Err(error)) => tracing::error!(
            stream_id,
            "Provider stream cleanup failed after completion: {error}"
        ),
        Err(error) => tracing::error!(
            stream_id,
            "Provider stream cleanup task failed after completion: {error}"
        ),
    }
}

fn background_outcome<T>(result: &Result<T, ApplicationError>) -> GenerationBackgroundOutcome {
    match result {
        Ok(_) => GenerationBackgroundOutcome::Succeeded,
        Err(ApplicationError::Cancelled(_)) => GenerationBackgroundOutcome::Cancelled,
        Err(ApplicationError::RateLimited(_)) => GenerationBackgroundOutcome::Failed {
            status_code: Some(429),
        },
        Err(_) => GenerationBackgroundOutcome::Failed { status_code: None },
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    use super::*;

    #[tokio::test]
    async fn provider_done_waits_for_provider_cleanup() {
        let (stop_provider, mut provider_cancel) = watch::channel(false);
        let cleaned_up = Arc::new(AtomicBool::new(false));
        let generation_task = tokio::spawn({
            let cleaned_up = cleaned_up.clone();
            async move {
                provider_cancel.changed().await.unwrap();
                cleaned_up.store(true, Ordering::SeqCst);
                Ok::<(), ApplicationError>(())
            }
        });

        finish_provider_after_done("stream-1", stop_provider, generation_task).await;

        assert!(cleaned_up.load(Ordering::SeqCst));
    }

    #[tokio::test]
    async fn until_cancelled_observes_already_cancelled_receiver_and_ignores_dropped_sender() {
        let (sender, mut initial) = watch::channel(false);
        sender.send(true).unwrap();
        let _ = initial.borrow_and_update();
        let cloned = initial.clone();

        let cancelled = until_cancelled(
            std::future::pending::<Result<(), ApplicationError>>(),
            cloned,
        )
        .await;
        assert!(matches!(cancelled, Err(ApplicationError::Cancelled(_))));

        let (sender, cancel) = watch::channel(false);
        drop(sender);
        let completed = until_cancelled(
            async {
                tokio::task::yield_now().await;
                Ok::<_, ApplicationError>(42)
            },
            cancel,
        )
        .await;
        assert_eq!(completed.unwrap(), 42);
    }

    #[tokio::test]
    async fn a_request_id_is_taken_until_its_run_ends_or_is_dropped() {
        let runtime = GenerationRuntime::new(None, true);
        let request = runtime.register_request("req").unwrap();
        assert!(matches!(
            runtime.register_request("req"),
            Err(ApplicationError::Conflict(_))
        ));

        let (entered_tx, entered_rx) = tokio::sync::oneshot::channel();
        {
            let run = runtime.run_request(request, false, None, async move {
                let _ = entered_tx.send(());
                std::future::pending::<Result<(), ApplicationError>>().await
            });
            tokio::select! {
                _ = run => panic!("pending generation should not resolve"),
                _ = entered_rx => {}
            }
        }

        let request = runtime.register_request("req").unwrap();
        runtime
            .run_request(request, false, None, async {
                Ok::<_, ApplicationError>(())
            })
            .await
            .unwrap();
        assert!(runtime.register_request("req").is_ok());
    }

    #[tokio::test]
    async fn interrupt_cleanup_runs_once_only_for_a_started_generation_that_is_cancelled() {
        let runtime = Arc::new(GenerationRuntime::new(None, true));
        let cleanups = Arc::new(AtomicUsize::new(0));
        let cleanup = || -> Option<InterruptCleanup> {
            let cleanups = cleanups.clone();
            Some(Box::pin(async move {
                cleanups.fetch_add(1, Ordering::SeqCst);
            }))
        };

        let completed = runtime.register_request("completed").unwrap();
        runtime
            .run_request(completed, false, cleanup(), async {
                Ok::<_, ApplicationError>(())
            })
            .await
            .unwrap();
        assert_eq!(cleanups.load(Ordering::SeqCst), 0);

        let started = AtomicBool::new(false);
        let waiting = runtime.register_request("cancelled-before-run").unwrap();
        assert!(runtime.cancel_request("cancelled-before-run"));
        let result = runtime
            .run_request(waiting, false, cleanup(), async {
                started.store(true, Ordering::SeqCst);
                Ok::<_, ApplicationError>(())
            })
            .await;
        assert!(matches!(result, Err(ApplicationError::Cancelled(_))));
        assert!(!started.load(Ordering::SeqCst));
        assert_eq!(cleanups.load(Ordering::SeqCst), 0);

        let (entered_tx, entered_rx) = tokio::sync::oneshot::channel();
        let running = runtime.register_request("cancelled").unwrap();
        let generation = runtime.run_request(running, false, cleanup(), async move {
            let _ = entered_tx.send(());
            std::future::pending::<Result<(), ApplicationError>>().await
        });
        let cancel = async {
            entered_rx.await.unwrap();
            assert!(runtime.cancel_request("cancelled"));
        };
        let (result, ()) = tokio::join!(generation, cancel);

        assert!(matches!(result, Err(ApplicationError::Cancelled(_))));
        assert_eq!(cleanups.load(Ordering::SeqCst), 1);

        let (provider_done_tx, provider_done_rx) = tokio::sync::oneshot::channel();
        runtime
            .start_stream(
                "stream-done".to_string(),
                false,
                cleanup(),
                |sender, mut cancel| async move {
                    let _ = sender.send("[DONE]".to_string());
                    let _ = cancel.changed().await;
                    let _ = provider_done_tx.send(());
                    Ok(())
                },
            )
            .await
            .unwrap();
        let _ = runtime.read_stream("stream-done", 0).await.unwrap();
        provider_done_rx.await.unwrap();
        assert!(runtime.close_stream("stream-done").await);
        tokio::task::yield_now().await;
        assert_eq!(cleanups.load(Ordering::SeqCst), 1);

        let (stream_started_tx, stream_started_rx) = tokio::sync::oneshot::channel();
        let (interrupt_done_tx, interrupt_done_rx) = tokio::sync::oneshot::channel();
        runtime
            .start_stream(
                "stream-cancelled".to_string(),
                false,
                Some(Box::pin({
                    let cleanups = cleanups.clone();
                    async move {
                        cleanups.fetch_add(1, Ordering::SeqCst);
                        let _ = interrupt_done_tx.send(());
                    }
                })),
                |sender, _cancel| async move {
                    let _sender = sender;
                    let _ = stream_started_tx.send(());
                    std::future::pending::<Result<(), ApplicationError>>().await
                },
            )
            .await
            .unwrap();
        stream_started_rx.await.unwrap();
        assert!(runtime.close_stream("stream-cancelled").await);
        interrupt_done_rx.await.unwrap();
        assert_eq!(cleanups.load(Ordering::SeqCst), 2);
    }

    #[tokio::test]
    async fn quiet_background_tasks_and_external_leases_protect_without_completion_alerts() {
        #[derive(Default)]
        struct RecordingBackground {
            events: Mutex<Vec<String>>,
        }

        impl GenerationBackgroundRuntime for RecordingBackground {
            fn start(&self, task_id: &str, notice: GenerationNotice) -> Result<bool, DomainError> {
                self.events
                    .lock()
                    .unwrap()
                    .push(format!("start:{task_id}:{notice:?}"));
                Ok(true)
            }

            fn finish(
                &self,
                task_id: &str,
                outcome: GenerationBackgroundOutcome,
                notify_completion: bool,
            ) -> Result<(), DomainError> {
                self.events
                    .lock()
                    .unwrap()
                    .push(format!("finish:{task_id}:{outcome:?}:{notify_completion}"));
                Ok(())
            }
        }

        let recording = Arc::new(RecordingBackground::default());
        let runtime = GenerationRuntime::new(Some(recording.clone()), true);

        let value = runtime
            .run_quiet_background_task("sd:req-1", async { Ok::<_, ApplicationError>(7) })
            .await
            .unwrap();
        assert_eq!(value, 7);

        runtime.begin_quiet_background_lease("ext-bg:lease-1");
        runtime.end_quiet_background_lease("ext-bg:lease-1", true);
        // Ending an already-released lease is a no-op.
        runtime.end_quiet_background_lease("ext-bg:lease-1", false);

        assert_eq!(
            *recording.events.lock().unwrap(),
            [
                "start:sd:req-1:Quiet",
                "finish:sd:req-1:Succeeded:false",
                "start:ext-bg:lease-1:Quiet",
                "finish:ext-bg:lease-1:Succeeded:false",
            ]
        );
    }

    #[tokio::test]
    async fn main_character_name_is_forwarded_only_for_non_quiet_main_generations() {
        #[derive(Default)]
        struct LabelRecordingBackground {
            events: Mutex<Vec<String>>,
        }

        impl GenerationBackgroundRuntime for LabelRecordingBackground {
            fn start(&self, task_id: &str, notice: GenerationNotice) -> Result<bool, DomainError> {
                self.start_with_label(task_id, notice, None)
            }

            fn start_with_label(
                &self,
                task_id: &str,
                notice: GenerationNotice,
                character_name: Option<&str>,
            ) -> Result<bool, DomainError> {
                self.events.lock().unwrap().push(format!(
                    "start:{task_id}:{notice:?}:{}",
                    character_name.unwrap_or("-")
                ));
                Ok(true)
            }

            fn finish(
                &self,
                task_id: &str,
                outcome: GenerationBackgroundOutcome,
                notify_completion: bool,
            ) -> Result<(), DomainError> {
                self.events
                    .lock()
                    .unwrap()
                    .push(format!("finish:{task_id}:{outcome:?}:{notify_completion}"));
                Ok(())
            }
        }

        let main_payload: Map<String, Value> = serde_json::from_value(serde_json::json!({
            "type": "normal",
            "char_name": "  基米  "
        }))
        .unwrap();
        let quiet_payload: Map<String, Value> = serde_json::from_value(serde_json::json!({
            "type": "quiet",
            "char_name": "基米"
        }))
        .unwrap();
        let plugin_payload: Map<String, Value> = serde_json::from_value(serde_json::json!({
            "model": "gemini-2.5-pro",
            "stream": true
        }))
        .unwrap();

        assert_eq!(
            extract_main_character_name(&main_payload).as_deref(),
            Some("基米")
        );
        assert_eq!(extract_main_character_name(&quiet_payload), None);
        assert_eq!(extract_main_character_name(&plugin_payload), None);

        let recording = Arc::new(LabelRecordingBackground::default());
        let runtime = GenerationRuntime::new(Some(recording.clone()), true);

        let req_main = runtime.register_request("main-1").unwrap();
        runtime
            .run_request_with_character(req_main, false, Some("基米"), None, async {
                Ok::<_, ApplicationError>(())
            })
            .await
            .unwrap();

        let req_plugin = runtime.register_request("plugin-1").unwrap();
        runtime
            .run_request_with_character(req_plugin, true, Some("基米"), None, async {
                Ok::<_, ApplicationError>(())
            })
            .await
            .unwrap();

        assert_eq!(
            *recording.events.lock().unwrap(),
            [
                "start:main-1:Standard:基米",
                "finish:main-1:Succeeded:true",
                "start:plugin-1:Quiet:-",
                "finish:plugin-1:Succeeded:false",
            ]
        );
    }
}
