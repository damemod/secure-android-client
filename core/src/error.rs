use thiserror::Error;

#[derive(Error, Debug)]
pub enum CoreError {
    #[error("network: {0}")]
    Network(String),

    #[error("host not allowed: {0}")]
    HostNotAllowed(String),

    #[error("parse: {0}")]
    Parse(String),

    #[error("plugin invalid: {0}")]
    PluginInvalid(String),

    #[error("capability denied: {0}")]
    CapabilityDenied(String),

    #[error("storage: {0}")]
    Storage(String),

    #[error("io: {0}")]
    Io(#[from] std::io::Error),

    #[error("json: {0}")]
    Json(#[from] serde_json::Error),
}

pub type Result<T> = std::result::Result<T, CoreError>;
