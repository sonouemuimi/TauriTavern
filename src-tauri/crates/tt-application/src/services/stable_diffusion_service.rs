use std::sync::Arc;

use serde_json::Value;
use url::Url;

use crate::dto::stable_diffusion_dto::{SdRouteResponseDto, SdRouteResponseKindDto};
use crate::errors::ApplicationError;
use crate::services::generation_runtime::GenerationRuntime;
use crate::services::request_cancellation::CancellationRegistry;
use tt_domain::models::secret::SecretKeys;
use tt_ports::repositories::secret_repository::SecretRepository;
use tt_ports::repositories::stable_diffusion_repository::{
    SdRouteCredentials, SdRouteRequest, SdRouteResponseKind, StableDiffusionRepository,
};

const COMFY_WORKFLOW_ROUTES: [&str; 5] = [
    "comfy/workflows",
    "comfy/workflow",
    "comfy/save-workflow",
    "comfy/delete-workflow",
    "comfy/rename-workflow",
];

pub struct StableDiffusionService {
    repository: Arc<dyn StableDiffusionRepository>,
    secret_repository: Arc<dyn SecretRepository>,
    generation_runtime: Arc<GenerationRuntime>,
    active_requests: CancellationRegistry,
}

impl StableDiffusionService {
    pub fn new(
        repository: Arc<dyn StableDiffusionRepository>,
        secret_repository: Arc<dyn SecretRepository>,
        generation_runtime: Arc<GenerationRuntime>,
    ) -> Self {
        Self {
            repository,
            secret_repository,
            generation_runtime,
            active_requests: CancellationRegistry::default(),
        }
    }

    pub fn resolve_user_endpoint(
        &self,
        path: &str,
        body: &Value,
    ) -> Result<Option<Url>, ApplicationError> {
        let path = normalize_path(path);
        if is_workers_ai_route(&path) || COMFY_WORKFLOW_ROUTES.contains(&path.as_str()) {
            return Ok(None);
        }
        let Some(url) = body
            .get("url")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|url| !url.is_empty())
        else {
            return Ok(None);
        };
        Url::parse(url).map(Some).map_err(|error| {
            ApplicationError::ValidationError(format!("Invalid server URL {url:?}: {error}"))
        })
    }

    pub async fn handle_request(
        &self,
        request_id: &str,
        path: String,
        body: Value,
    ) -> Result<SdRouteResponseDto, ApplicationError> {
        let path = normalize_path(&path);
        let credentials = if is_workers_ai_route(&path) {
            let Some(api_key) = self
                .secret_repository
                .read_secret(SecretKeys::WORKERS_AI, None)
                .await?
                .map(|value| value.trim().to_string())
                .filter(|value| !value.is_empty())
            else {
                return Ok(text_response(
                    400,
                    "Cloudflare Workers AI API key is required",
                ));
            };
            SdRouteCredentials::WorkersAi { api_key }
        } else {
            SdRouteCredentials::None
        };

        let request = self.active_requests.register(request_id)?;
        let background_task_id = format!("sd:{request_id}");
        let result = self
            .generation_runtime
            .run_quiet_background_task(&background_task_id, async {
                self.repository
                    .handle(
                        SdRouteRequest {
                            path,
                            body,
                            credentials,
                        },
                        request.receiver(),
                    )
                    .await
                    .map_err(ApplicationError::from)
            })
            .await;
        drop(request);

        let response = result?;

        Ok(SdRouteResponseDto {
            status: response.status,
            kind: match response.kind {
                SdRouteResponseKind::Json => SdRouteResponseKindDto::Json,
                SdRouteResponseKind::Text => SdRouteResponseKindDto::Text,
                SdRouteResponseKind::Empty => SdRouteResponseKindDto::Empty,
            },
            body: response.body,
        })
    }

    pub fn cancel_request(&self, request_id: &str) -> bool {
        self.active_requests.cancel(request_id)
    }
}

fn normalize_path(path: &str) -> String {
    path.trim().trim_matches('/').to_ascii_lowercase()
}

fn is_workers_ai_route(path: &str) -> bool {
    matches!(path, "workersai/models" | "workersai/generate")
}

fn text_response(status: u16, message: impl Into<String>) -> SdRouteResponseDto {
    SdRouteResponseDto {
        status,
        kind: SdRouteResponseKindDto::Text,
        body: Value::String(message.into()),
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Mutex;

    use async_trait::async_trait;
    use serde_json::json;
    use tokio::sync::watch;
    use tt_domain::errors::DomainError;
    use tt_domain::models::secret::Secrets;
    use tt_ports::generation_background::{
        GenerationBackgroundOutcome, GenerationBackgroundRuntime, GenerationNotice,
    };
    use tt_ports::repositories::stable_diffusion_repository::SdRouteResponse;

    use super::*;

    struct StubSdRepo;

    #[async_trait]
    impl StableDiffusionRepository for StubSdRepo {
        async fn handle(
            &self,
            _request: SdRouteRequest,
            _cancel: watch::Receiver<bool>,
        ) -> Result<SdRouteResponse, DomainError> {
            Ok(SdRouteResponse {
                status: 200,
                kind: SdRouteResponseKind::Json,
                body: json!({ "ok": true }),
            })
        }
    }

    struct StubSecretRepo;

    #[async_trait]
    impl SecretRepository for StubSecretRepo {
        async fn save(&self, _secrets: &Secrets) -> Result<(), DomainError> {
            Ok(())
        }

        async fn load(&self) -> Result<Secrets, DomainError> {
            Ok(Secrets::default())
        }

        async fn clear_cache(&self) -> Result<(), DomainError> {
            Ok(())
        }

        async fn write_secret(
            &self,
            _key: &str,
            _value: &str,
            _label: &str,
        ) -> Result<String, DomainError> {
            Ok(String::new())
        }

        async fn read_secret(
            &self,
            _key: &str,
            _id: Option<&str>,
        ) -> Result<Option<String>, DomainError> {
            Ok(None)
        }

        async fn delete_secret(&self, _key: &str, _id: Option<&str>) -> Result<(), DomainError> {
            Ok(())
        }

        async fn rotate_secret(&self, _key: &str, _id: &str) -> Result<(), DomainError> {
            Ok(())
        }

        async fn rename_secret(
            &self,
            _key: &str,
            _id: &str,
            _label: &str,
        ) -> Result<(), DomainError> {
            Ok(())
        }
    }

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

    #[tokio::test]
    async fn handle_request_holds_quiet_generation_background_lease() {
        let background = Arc::new(RecordingBackground::default());
        let runtime = Arc::new(GenerationRuntime::new(Some(background.clone()), true));
        let service =
            StableDiffusionService::new(Arc::new(StubSdRepo), Arc::new(StubSecretRepo), runtime);

        let response = service
            .handle_request("img-1", "comfy/generate".to_string(), json!({}))
            .await
            .unwrap();

        assert_eq!(response.status, 200);
        assert_eq!(
            *background.events.lock().unwrap(),
            ["start:sd:img-1:Quiet", "finish:sd:img-1:Succeeded:false"]
        );
    }
}
