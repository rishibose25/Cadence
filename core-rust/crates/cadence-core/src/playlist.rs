use serde::{Deserialize, Serialize};

use crate::error::CoreError;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct PlaylistTrackEntry {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub duration_seconds: Option<u32>,
    pub uri: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct ParsedPlaylist {
    pub title: String,
    pub tracks: Vec<PlaylistTrackEntry>,
}

pub trait PlaylistImporter: Send + Sync {
    fn import_m3u(&self, raw: &str, default_title: &str) -> Result<ParsedPlaylist, CoreError>;
    fn import_json(&self, raw: &str, default_title: &str) -> Result<ParsedPlaylist, CoreError>;
}

pub trait PlaylistExporter: Send + Sync {
    fn export_m3u(&self, playlist: &ParsedPlaylist) -> Result<String, CoreError>;
    fn export_json(&self, playlist: &ParsedPlaylist) -> Result<String, CoreError>;
}

#[derive(Debug, Default)]
pub struct StandardPlaylistPortability;

impl PlaylistImporter for StandardPlaylistPortability {
    fn import_m3u(&self, raw: &str, default_title: &str) -> Result<ParsedPlaylist, CoreError> {
        let mut playlist_title = default_title.trim().to_string();
        if playlist_title.is_empty() {
            playlist_title = "Imported M3U Playlist".to_string();
        }

        let mut tracks = Vec::new();
        let mut pending_duration: Option<u32> = None;
        let mut pending_artist: Option<String> = None;
        let mut pending_title: Option<String> = None;

        for (idx, raw_line) in raw.lines().enumerate() {
            let line = raw_line.trim().trim_start_matches('\u{feff}');
            if line.is_empty() || line.eq_ignore_ascii_case("#EXTM3U") {
                continue;
            }
            if let Some(name) = line.strip_prefix("#PLAYLIST:") {
                let cleaned = name.trim();
                if !cleaned.is_empty() {
                    playlist_title = cleaned.to_string();
                }
                continue;
            }
            if let Some(extinf) = line.strip_prefix("#EXTINF:") {
                let (dur, meta) = match extinf.split_once(',') {
                    Some((d, m)) => (d.trim(), m.trim()),
                    None => (extinf.trim(), ""),
                };
                pending_duration = dur
                    .split_whitespace()
                    .next()
                    .and_then(|s| s.parse::<i64>().ok())
                    .filter(|&d| d > 0)
                    .map(|d| d as u32);
                if let Some((artist, title)) = meta.split_once(" - ") {
                    pending_artist = Some(artist.trim().to_string());
                    pending_title = Some(title.trim().to_string());
                } else if !meta.is_empty() {
                    pending_title = Some(meta.to_string());
                }
                continue;
            }
            if line.starts_with('#') {
                continue;
            }

            let title_fallback = line
                .rsplit(['/', '\\'])
                .next()
                .unwrap_or(line)
                .rsplit_once('.')
                .map(|(stem, _)| stem)
                .unwrap_or(line)
                .replace('_', " ");

            let title = pending_title
                .take()
                .filter(|t| !t.is_empty())
                .unwrap_or_else(|| title_fallback.trim().to_string());
            let artist = pending_artist
                .take()
                .filter(|a| !a.is_empty())
                .unwrap_or_else(|| "Unknown Artist".to_string());

            if !title.is_empty() {
                tracks.push(PlaylistTrackEntry {
                    id: format!("m3u_{}_{}", idx + 1, tracks.len() + 1),
                    title,
                    artist,
                    album: playlist_title.clone(),
                    duration_seconds: pending_duration.take(),
                    uri: Some(line.to_string()),
                });
            } else {
                pending_duration = None;
            }
        }

        if tracks.is_empty() {
            return Err(CoreError::IoError {
                detail: "No playable track entries found in M3U file".to_string(),
            });
        }

        Ok(ParsedPlaylist {
            title: playlist_title,
            tracks,
        })
    }

    fn import_json(&self, raw: &str, default_title: &str) -> Result<ParsedPlaylist, CoreError> {
        let trimmed = raw.trim().trim_start_matches('\u{feff}');
        if trimmed.is_empty() {
            return Err(CoreError::Serialization {
                detail: "Playlist JSON is empty".to_string(),
            });
        }

        if let Ok(parsed) = serde_json::from_str::<ParsedPlaylist>(trimmed) {
            if !parsed.tracks.is_empty() {
                return Ok(parsed);
            }
        }

        if let Ok(entries) = serde_json::from_str::<Vec<PlaylistTrackEntry>>(trimmed) {
            if !entries.is_empty() {
                let title = if default_title.trim().is_empty() {
                    "Imported JSON Playlist".to_string()
                } else {
                    default_title.trim().to_string()
                };
                return Ok(ParsedPlaylist {
                    title,
                    tracks: entries,
                });
            }
        }

        Err(CoreError::Serialization {
            detail: "Unsupported or empty JSON playlist structure".to_string(),
        })
    }
}

impl PlaylistExporter for StandardPlaylistPortability {
    fn export_m3u(&self, playlist: &ParsedPlaylist) -> Result<String, CoreError> {
        let mut out = String::from("#EXTM3U\n");
        let clean_title = playlist.title.replace(['\r', '\n'], " ").trim().to_string();
        if !clean_title.is_empty() {
            out.push_str(&format!("#PLAYLIST:{clean_title}\n"));
        }
        for track in &playlist.tracks {
            let dur = track.duration_seconds.map(|d| d as i64).unwrap_or(-1);
            let artist = track.artist.replace(['\r', '\n'], " ");
            let title = track.title.replace(['\r', '\n'], " ");
            out.push_str(&format!("#EXTINF:{dur},{artist} - {title}\n"));
            let location = track
                .uri
                .clone()
                .filter(|u| !u.trim().is_empty())
                .unwrap_or_else(|| format!("cadence://track/{}", track.id));
            out.push_str(&format!("{location}\n"));
        }
        Ok(out)
    }

    fn export_json(&self, playlist: &ParsedPlaylist) -> Result<String, CoreError> {
        serde_json::to_string_pretty(playlist).map_err(|err| CoreError::Serialization {
            detail: err.to_string(),
        })
    }
}

/// Normalizes track titles by stripping edition/remaster/featuring suffixes and punctuation
/// so fuzzy Jaro-Winkler matching focuses on core musical identity.
pub fn normalize_match_title(raw: &str) -> String {
    let mut text = raw.to_lowercase();
    for (open, close) in [('(', ')'), ('[', ']')] {
        let mut cleaned = String::with_capacity(text.len());
        let mut depth = 0usize;
        for ch in text.chars() {
            if ch == open {
                depth += 1;
            } else if ch == close && depth > 0 {
                depth -= 1;
            } else if depth == 0 {
                cleaned.push(ch);
            }
        }
        text = cleaned;
    }

    for marker in [
        " - remastered",
        " - remaster",
        " - radio edit",
        " - official audio",
        " - official video",
        " - lyric video",
        " - live",
        " feat.",
        " feat ",
        " ft.",
        " ft ",
    ] {
        if let Some(pos) = text.find(marker) {
            text.truncate(pos);
        }
    }

    let filtered: String = text
        .chars()
        .map(|c| if c.is_alphanumeric() || c.is_whitespace() { c } else { ' ' })
        .collect();

    filtered.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Pure-Rust Jaro-Winkler string similarity in `[0.0, 1.0]`.
pub fn jaro_winkler_similarity(a: &str, b: &str) -> f64 {
    let s1: Vec<char> = a.chars().collect();
    let s2: Vec<char> = b.chars().collect();

    if s1.is_empty() && s2.is_empty() {
        return 1.0;
    }
    if s1.is_empty() || s2.is_empty() {
        return 0.0;
    }
    if s1 == s2 {
        return 1.0;
    }

    let match_distance = (s1.len().max(s2.len()) / 2).saturating_sub(1);
    let mut s1_matches = vec![false; s1.len()];
    let mut s2_matches = vec![false; s2.len()];
    let mut matches = 0usize;

    for (i, &c1) in s1.iter().enumerate() {
        let start = i.saturating_sub(match_distance);
        let end = (i + match_distance + 1).min(s2.len());
        for j in start..end {
            if !s2_matches[j] && c1 == s2[j] {
                s1_matches[i] = true;
                s2_matches[j] = true;
                matches += 1;
                break;
            }
        }
    }

    if matches == 0 {
        return 0.0;
    }

    let mut k = 0usize;
    let mut transpositions = 0usize;
    for (i, &matched) in s1_matches.iter().enumerate() {
        if !matched {
            continue;
        }
        while !s2_matches[k] {
            k += 1;
        }
        if s1[i] != s2[k] {
            transpositions += 1;
        }
        k += 1;
    }

    let m = matches as f64;
    let t = (transpositions as f64) / 2.0;
    let jaro = ((m / s1.len() as f64) + (m / s2.len() as f64) + ((m - t) / m)) / 3.0;

    let prefix_len = s1
        .iter()
        .zip(s2.iter())
        .take(4)
        .take_while(|(c1, c2)| c1 == c2)
        .count() as f64;

    (jaro + prefix_len * 0.1 * (1.0 - jaro)).clamp(0.0, 1.0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn m3u_roundtrip_parses_and_exports() {
        let portability = StandardPlaylistPortability;
        let sample = "#EXTM3U\n#PLAYLIST:Late Night\n#EXTINF:215,Nadia Thorne - Midnight Echo\nyt:ytm_1\n";
        let parsed = portability.import_m3u(sample, "Fallback").expect("m3u");
        assert_eq!(parsed.title, "Late Night");
        assert_eq!(parsed.tracks.len(), 1);
        assert_eq!(parsed.tracks[0].artist, "Nadia Thorne");
        assert_eq!(parsed.tracks[0].title, "Midnight Echo");
        assert_eq!(parsed.tracks[0].duration_seconds, Some(215));

        let exported = portability.export_m3u(&parsed).expect("export");
        assert!(exported.contains("#PLAYLIST:Late Night"));
        assert!(exported.contains("#EXTINF:215,Nadia Thorne - Midnight Echo"));
    }

    #[test]
    fn normalize_and_jaro_winkler_score_high_for_remasters() {
        let left = normalize_match_title("Midnight Echo (2024 Remastered) feat. Orion");
        let right = normalize_match_title("Midnight Echo - Radio Edit");
        assert_eq!(left, "midnight echo");
        assert_eq!(right, "midnight echo");
        assert!(jaro_winkler_similarity(&left, &right) > 0.99);
    }
}
