use crate::db::{SqliteStore, query_opt};
use crate::error::StorageError;
use crate::store::{LinkPreviewDataDto, check_finite};
use rusqlite::params;

impl SqliteStore {
    pub fn save_link_preview(&self, dto: &LinkPreviewDataDto) -> Result<(), StorageError> {
        check_finite(dto.fetched_at, "fetched_at")?;
        let _ = self.exec_write(
            "INSERT OR REPLACE INTO link_preview_data (url, title, image_data, icon_data, image_width, image_height, fetched_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7);",
            params![
                &dto.url,
                dto.title.as_deref(),
                dto.image_data.as_deref(),
                dto.icon_data.as_deref(),
                dto.image_width,
                dto.image_height,
                dto.fetched_at,
            ],
        )?;
        Ok(())
    }

    pub fn prune_link_previews(
        &self,
        older_than: f64,
        max_rows: usize,
    ) -> Result<(), StorageError> {
        check_finite(older_than, "older_than")?;
        self.with_write_tx(|tx| {
            if older_than > 0.0 {
                tx.execute(
                    "DELETE FROM link_preview_data WHERE fetched_at < ?1;",
                    params![older_than],
                )?;
            }
            let keep = i64::try_from(max_rows).unwrap_or(i64::MAX);
            tx.execute(
                "DELETE FROM link_preview_data
                 WHERE url NOT IN (
                     SELECT url FROM link_preview_data ORDER BY fetched_at DESC LIMIT ?1
                 );",
                params![keep],
            )?;
            Ok(())
        })
    }

    pub fn clear_link_previews(&self) -> Result<(), StorageError> {
        let _ = self.exec_write("DELETE FROM link_preview_data;", [])?;
        Ok(())
    }

    pub fn fetch_link_preview(
        &self,
        url: &str,
    ) -> Result<Option<LinkPreviewDataDto>, StorageError> {
        self.with_read(|conn| {
            query_opt(
                conn,
                "SELECT url, title, image_data, icon_data, image_width, image_height, fetched_at FROM link_preview_data WHERE url = ?1 LIMIT 1;",
                [url],
                |r| {
                    crate::db::row_dto!(r => LinkPreviewDataDto {
                        url: g 0, title: g 1, image_data: g 2, icon_data: g 3,
                        image_width: g 4, image_height: g 5, fetched_at: g 6,
                    })
                },
            )
        })
    }
}
