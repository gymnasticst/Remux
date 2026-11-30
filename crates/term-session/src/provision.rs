//! One-shot provisioning of a fresh Debian rootfs.
//!
//! Runs inside PRoot after the image is unpacked: base tools first, then Node.js
//! 24 from NodeSource. Debian trixie ships an older Node, so the NodeSource
//! repository is added explicitly.

use std::path::Path;
use std::process::Command;

use crate::args::LaunchOptions;

/// Packages every install gets: network tools, editors, build chain, Python.
pub const BASE_PACKAGES: &[&str] = &[
    "ca-certificates",
    "curl",
    "wget",
    "git",
    "gnupg",
    "nano",
    "less",
    "unzip",
    "zip",
    "htop",
    "sudo",
    "python3",
    "python3-pip",
    "build-essential",
];

pub const NODE_MAJOR: u32 = 24;

/// The provisioning script, run through `/bin/bash -lc`.
pub fn script() -> String {
    format!(
        "set -e\n\
         export DEBIAN_FRONTEND=noninteractive\n\
         apt-get update\n\
         apt-get install -y --no-install-recommends {packages}\n\
         install -d -m 0755 /usr/share/keyrings\n\
         curl -fsSL https://deb.nodesource.com/gpgkey/nodesource-repo.gpg.key \\\n\
           | gpg --dearmor -o /usr/share/keyrings/nodesource.gpg\n\
         echo 'deb [signed-by=/usr/share/keyrings/nodesource.gpg] https://deb.nodesource.com/node_{node}.x nodistro main' \\\n\
           > /etc/apt/sources.list.d/nodesource.list\n\
         apt-get update\n\
         apt-get install -y nodejs\n\
         node -v\n\
         npm -v\n",
        packages = BASE_PACKAGES.join(" "),
        node = NODE_MAJOR
    )
}

/// Outcome of a provisioning run, with the tail of the log for the UI.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProvisionResult {
    pub exit_code: i32,
    pub log_tail: String,
}

/// Runs the script inside the Debian rootfs through PRoot.
#[cfg(unix)]
pub fn run(rootfs: &Path, proot: &Path, data_dir: &Path) -> Result<ProvisionResult, String> {
    let mut options = LaunchOptions::proot(rootfs, proot);
    options.extra_env.push((
        "LD_LIBRARY_PATH".into(),
        data_dir.join("proot-env/usr/lib").to_string_lossy().into_owned(),
    ));
    options.extra_env.push((
        "PROOT_TMP_DIR".into(),
        data_dir.join("tmp").to_string_lossy().into_owned(),
    ));
    let args = options.args_for_command(&["/bin/bash", "-lc", &script()]);

    let output = Command::new(options.program())
        .args(&args)
        .env_clear()
        .envs(options.env())
        .output()
        .map_err(|e| e.to_string())?;

    let mut log = String::from_utf8_lossy(&output.stdout).into_owned();
    log.push_str(&String::from_utf8_lossy(&output.stderr));
    let tail: Vec<&str> = log.lines().rev().take(40).collect();
    let log_tail = tail.into_iter().rev().collect::<Vec<_>>().join("\n");

    Ok(ProvisionResult {
        exit_code: output.status.code().unwrap_or(-1),
        log_tail,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn script_installs_base_packages_and_node_24() {
        let script = script();
        for pkg in BASE_PACKAGES {
            assert!(script.contains(pkg), "missing package {pkg}");
        }
        assert!(script.contains("node_24.x"));
        assert!(script.contains("apt-get install -y nodejs"));
        assert!(script.contains("DEBIAN_FRONTEND=noninteractive"));
        assert!(script.contains("nodesource"));
        assert!(script.contains("node -v"));
    }

    #[test]
    fn command_tail_is_appended_after_proot_arguments() {
        let options = LaunchOptions::proot("/data/debian", "/data/bin/proot");
        let args = options.args_for_command(&["/bin/bash", "-lc", "true"]);
        assert_eq!(args[args.len() - 3..], ["/bin/bash", "-lc", "true"]);
        assert!(args.contains(&"-0".to_string()));
    }
}
