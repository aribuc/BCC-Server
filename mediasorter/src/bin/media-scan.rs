use std::{env, path::PathBuf};

use anyhow::Result;

#[tokio::main]
async fn main() -> Result<()> {
    let roots: Vec<PathBuf> = env::args_os().skip(1).map(PathBuf::from).collect();
    if roots.is_empty() {
        anyhow::bail!("Usage: media-scan <folder> [<folder> ...]");
    }

    let parallelism = std::thread::available_parallelism()
        .map(usize::from)
        .unwrap_or(4)
        .clamp(2, 16);
    for record in media_sorter_lib::scanner::scan_roots(roots, parallelism).await? {
        println!("{}", serde_json::to_string(&record)?);
    }
    Ok(())
}
