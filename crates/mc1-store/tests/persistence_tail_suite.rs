#![forbid(unsafe_code)]

mod common;

#[path = "persistence_tail/rooms_traces_snapshots_edges.rs"]
mod rooms_traces_snapshots_edges;

#[path = "persistence_tail/rx_log_edges.rs"]
mod rx_log_edges;

#[path = "persistence_tail/window_paging_edges.rs"]
mod window_paging_edges;
