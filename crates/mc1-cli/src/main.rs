#![forbid(unsafe_code)]

fn main() -> std::process::ExitCode {
    match mc1_cli::CliArgs::parse_from(std::env::args().skip(1)).and_then(mc1_cli::execute) {
        Ok(s) => (println!("{s}"), std::process::ExitCode::SUCCESS).1,
        Err(e) => (eprintln!("{e}"), std::process::ExitCode::from(1)).1,
    }
}
