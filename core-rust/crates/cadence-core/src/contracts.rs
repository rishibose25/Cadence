//! API contract models regenerated from `contracts/health.schema.json` and OpenAPI v1.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct DataApiQuotaEstimate {
    pub window_date_pt: String,
    pub resets_at_utc: String,
    pub general_used: u32,
    pub general_limit: u32,
    pub podcast_job_reserved: u32,
    pub search_used: u32,
    pub search_limit: u32,
    pub search_user_reserved: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct DataApiHealthStatus {
    pub enabled: bool,
    pub configured: bool,
    pub provider_status: String,
    pub circuit_state: String,
    pub search_primary: String,
    pub quota_estimate: DataApiQuotaEstimate,
    pub last_error: Option<String>,
    pub last_error_code: Option<String>,
    pub last_error_at: Option<String>,
    pub metadata_oldest_age_seconds: Option<u64>,
    pub metadata_newest_age_seconds: Option<u64>,
    pub cached_entries_count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct HealthResponseContract {
    pub status: String,
    pub service: String,
    pub version: String,
    pub contract_version: String,
    pub music_filter_active: bool,
    pub database_configured: bool,
    pub redis_configured: bool,
    pub data_api: Option<DataApiHealthStatus>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn health_contract_deserializes_with_data_api_block() {
        let json = r#"{
            "status": "ok",
            "service": "cadence-backend",
            "version": "0.2.0",
            "contract_version": "1.0.0",
            "music_filter_active": true,
            "database_configured": false,
            "redis_configured": true,
            "data_api": {
                "enabled": true,
                "configured": true,
                "provider_status": "active",
                "circuit_state": "closed",
                "search_primary": "innertube",
                "quota_estimate": {
                    "window_date_pt": "2026-12-06",
                    "resets_at_utc": "2026-12-07T08:00:00Z",
                    "general_used": 12,
                    "general_limit": 10000,
                    "podcast_job_reserved": 1500,
                    "search_used": 2,
                    "search_limit": 100,
                    "search_user_reserved": 80
                },
                "last_error": null,
                "last_error_code": null,
                "last_error_at": null,
                "metadata_oldest_age_seconds": 300,
                "metadata_newest_age_seconds": 15,
                "cached_entries_count": 42
            }
        }"#;
        let parsed: Result<HealthResponseContract, _> = serde_json::from_str(json);
        assert!(parsed.is_ok());
        if let Ok(health) = parsed {
            assert_eq!(health.status, "ok");
            assert!(health.data_api.is_some());
        }
    }
}
