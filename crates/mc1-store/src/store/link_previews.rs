use crate::db::{SqliteStore, query_opt};
use crate::error::StorageError;
use crate::store::LinkPreviewDataDto;
use rusqlite::params;

pub const LINK_PREVIEW_MAX_BLOB_BYTES: usize = 4 * 1024 * 1024;

impl SqliteStore {
    pub fn save_link_preview(&self, dto: &LinkPreviewDataDto) -> Result<(), StorageError> {
        let image_oversized = dto
            .image_data
            .as_ref()
            .is_some_and(|b| b.len() > LINK_PREVIEW_MAX_BLOB_BYTES);
        let image_data = if image_oversized {
            None
        } else {
            dto.image_data.as_deref()
        };
        let (image_width, image_height) = if image_oversized {
            (None, None)
        } else {
            (dto.image_width, dto.image_height)
        };
        let icon_data = dto
            .icon_data
            .as_deref()
            .filter(|b| b.len() <= LINK_PREVIEW_MAX_BLOB_BYTES);
        let _ = self.exec_write(
            "INSERT OR REPLACE INTO local_link_preview_data (url, title, image_data, icon_data, image_width, image_height, fetched_at_ms) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7);",
            params![
                &dto.url,
                dto.title.as_deref(),
                image_data,
                icon_data,
                image_width,
                image_height,
                dto.fetched_at_ms,
            ],
        )?;
        Ok(())
    }

    pub fn prune_link_previews(
        &self,
        older_than_ms: i64,
        max_rows: usize,
    ) -> Result<(), StorageError> {
        self.with_write_tx(|tx| {
            if older_than_ms > 0 {
                tx.execute(
                    "DELETE FROM local_link_preview_data WHERE fetched_at_ms < ?1;",
                    params![older_than_ms],
                )?;
            }
            let keep = i64::try_from(max_rows).unwrap_or(i64::MAX);
            tx.execute(
                "DELETE FROM local_link_preview_data
                 WHERE url NOT IN (
                     SELECT url FROM local_link_preview_data ORDER BY fetched_at_ms DESC LIMIT ?1
                 );",
                params![keep],
            )?;
            Ok(())
        })
    }

    pub fn clear_link_previews(&self) -> Result<(), StorageError> {
        let _ = self.exec_write("DELETE FROM local_link_preview_data;", [])?;
        Ok(())
    }

    pub fn fetch_link_preview(
        &self,
        url: &str,
    ) -> Result<Option<LinkPreviewDataDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                "SELECT url, title, image_data, icon_data, image_width, image_height, fetched_at_ms FROM local_link_preview_data WHERE url = ?1 LIMIT 1;",
                [url],
                |r| {
                    crate::db::row_dto!(r => LinkPreviewDataDto {
                        url: g 0, title: g 1, image_data: g 2, icon_data: g 3,
                        image_width: g 4, image_height: g 5, fetched_at_ms: g 6,
                    })
                },
            )
        })
    }
}
