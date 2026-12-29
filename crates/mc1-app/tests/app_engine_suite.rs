#![forbid(unsafe_code)]

mod common;

mod app_engine {
    mod ack_send_queue;
    mod edge_zeroize_deadlines;
    mod handshake;
    mod handshake_and_scope;
    mod identity;
    mod identity_and_erase;
    mod node_config_and_region_discovery;
    mod radio_erase;
    mod remote_admin;
    mod remote_admin_regressions;
    mod rooms_and_watchlist;
    mod rx_log;
    mod send_and_sync;
    mod settings_and_wifi;
    mod sync_channels;
    mod sync_contacts;
    mod sync_inbound;
}
