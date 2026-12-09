use thiserror::Error;

#[derive(Error, Debug)]
pub enum CoreError {
    #[error("relay requires HTTPS")]
    RelayHttpsRequired,
    #[error("compressed response exceeds wire size limit")]
    GzipInputTooLarge,
    #[error("document GET failed: HTTP {0}")]
    HttpStatus(u16),
    #[error("network: {0}")]
    Network(String),

    #[error("network: full media response exceeded read cap")]
    FullMediaResponseTooLarge,

    #[error("host not allowed: {0}")]
    HostNotAllowed(String),

    #[error("parse: HTML work limit exceeded")]
    HtmlWorkLimit,

    #[error("parse: {0}")]
    Parse(String),

    #[error(transparent)]
    ManifestImport(#[from] crate::plugin::ImportDiagnostic),

    #[error("plugin invalid: {0}")]
    PluginInvalid(String),

    #[error("capability denied: {0}")]
    CapabilityDenied(String),

    #[error("offline download storage limit reached")]
    DownloadStorageLimit,
    #[error("source registry exceeds size limit")]
    RegistryCapacity,

    #[error("storage: {0}")]
    Storage(String),

    #[error("io: {0}")]
    Io(#[from] std::io::Error),

    #[error("json: {0}")]
    Json(#[from] serde_json::Error),
}

pub type Result<T> = std::result::Result<T, CoreError>;
