use std::fs;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::state::LaunchLayout;

fn find_java_executable(runtime_dir: Option<&Path>, repo_root: Option<&Path>) -> Option<PathBuf> {
    let candidates_in = |base: &Path| -> Vec<PathBuf> {
        #[cfg(windows)]
        {
            vec![
                base.join("bin").join("javaw.exe"),
                base.join("bin").join("java.exe"),
            ]
        }
        #[cfg(not(windows))]
        {
            vec![base.join("bin").join("java")]
        }
    };

    // 1. 便携内置精简 JRE（优先级最高）
    if let Some(rt) = runtime_dir {
        for cand in candidates_in(&rt.join("jre")) {
            if cand.is_file() {
                return Some(cand);
            }
        }
    }

    // 2. 环境变量 JAVA_HOME
    if let Ok(java_home) = std::env::var("JAVA_HOME") {
        let trimmed = java_home.trim();
        if !trimmed.is_empty() {
            for cand in candidates_in(Path::new(trimmed)) {
                if cand.is_file() {
                    return Some(cand);
                }
            }
        }
    }

    // 3. 开发仓库外层 ../.tools/jdk21/*
    if let Some(root) = repo_root {
        if let Some(parent) = root.parent() {
            let jdk_dir = parent.join(".tools").join("jdk21");
            if let Ok(entries) = fs::read_dir(&jdk_dir) {
                for entry in entries.flatten() {
                    for cand in candidates_in(&entry.path()) {
                        if cand.is_file() {
                            return Some(cand);
                        }
                    }
                }
            }
        }
    }

    // 4. PATH 兜底
    #[cfg(windows)]
    {
        if let Ok(path_env) = std::env::var("PATH") {
            for entry in std::env::split_paths(&path_env) {
                let javaw = entry.join("javaw.exe");
                if javaw.is_file() {
                    return Some(javaw);
                }
                let java = entry.join("java.exe");
                if java.is_file() {
                    return Some(java);
                }
            }
        }
    }
    #[cfg(not(windows))]
    {
        if let Ok(path_env) = std::env::var("PATH") {
            for entry in std::env::split_paths(&path_env) {
                let java = entry.join("java");
                if java.is_file() {
                    return Some(java);
                }
            }
        }
    }

    None
}

fn find_repo_jar(repo_root: &Path) -> Option<PathBuf> {
    let libs = repo_root.join("build").join("libs");
    let current_version_jar = libs.join(format!("zeqi-{}.jar", env!("CARGO_PKG_VERSION")));
    if current_version_jar.is_file() {
        return Some(current_version_jar);
    }
    let mut candidates: Vec<(SystemTime, PathBuf)> = Vec::new();
    if let Ok(entries) = fs::read_dir(&libs) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.extension().and_then(|e| e.to_str()) == Some("jar") {
                let name = p.file_name().and_then(|n| n.to_str()).unwrap_or("");
                if !name.ends_with("-plain.jar") {
                    let modified = p
                        .metadata()
                        .and_then(|m| m.modified())
                        .unwrap_or(UNIX_EPOCH);
                    candidates.push((modified, p));
                }
            }
        }
    }
    candidates.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| b.1.cmp(&a.1)));
    candidates.into_iter().next().map(|(_, p)| p)
}

fn home_dir() -> PathBuf {
    std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/tmp"))
}

pub(super) fn discover_launch_layout() -> Result<LaunchLayout, String> {
    let exe_dir = std::env::current_exe()
        .map_err(|e| format!("无法获取当前可执行文件路径: {e}"))?
        .parent()
        .ok_or_else(|| "无法解析程序所在目录".to_string())?
        .to_path_buf();

    // 0. macOS .app 包：<ZeQi.app>/Contents/Resources/app/zeqi.jar，数据放用户目录
    #[cfg(target_os = "macos")]
    {
        if let Some(contents_dir) = exe_dir.parent() {
            let resources = contents_dir.join("Resources");
            let bundle_jar = resources.join("app").join("zeqi.jar");
            if bundle_jar.is_file() {
                let runtime_dir = resources.join("runtime");
                let data_dir = home_dir()
                    .join("Library")
                    .join("Application Support")
                    .join("ZeQi")
                    .join("data");
                let logs_dir = data_dir.join("logs");
                let template_db = resources.join("app").join("template").join("zeqi.db");
                let java_exe = find_java_executable(Some(&runtime_dir), None).ok_or_else(|| {
                    format!(
                        "未找到 Java 21 运行时（已检查 {} 与系统 JAVA_HOME）。请确认安装包 runtime/jre 目录完整。",
                        runtime_dir.join("jre").display()
                    )
                })?;
                return Ok(LaunchLayout {
                    mode: "APP_BUNDLE",
                    work_dir: resources,
                    jar_path: bundle_jar,
                    java_exe,
                    runtime_dir: Some(runtime_dir),
                    data_dir: Some(data_dir),
                    template_db: template_db.is_file().then_some(template_db),
                    launcher_log: logs_dir.join("launcher.log"),
                    logs_dir,
                });
            }
        }
    }

    // 1. 便携分发目录：<exe_dir>/app/zeqi.jar
    let portable_jar = exe_dir.join("app").join("zeqi.jar");
    if portable_jar.is_file() {
        let runtime_dir = exe_dir.join("runtime");
        let data_dir = exe_dir.join("data");
        let logs_dir = data_dir.join("logs");
        let template_db = exe_dir.join("app").join("template").join("zeqi.db");
        let java_exe = find_java_executable(Some(&runtime_dir), None).ok_or_else(|| {
            format!(
                "未找到 Java 21 运行时（已检查 {} 与系统 JAVA_HOME）。请确认安装包 runtime/jre 目录完整。",
                runtime_dir.join("jre").display()
            )
        })?;
        return Ok(LaunchLayout {
            mode: "PORTABLE",
            work_dir: exe_dir.clone(),
            jar_path: portable_jar,
            java_exe,
            runtime_dir: Some(runtime_dir),
            data_dir: Some(data_dir),
            template_db: template_db.is_file().then_some(template_db),
            launcher_log: logs_dir.join("launcher.log"),
            logs_dir,
        });
    }

    // 2. 开发调试模式：从 exe 目录或当前目录向上寻找源码仓库根目录
    let mut probe = Some(exe_dir.as_path());
    while let Some(dir) = probe {
        if dir.join("build.gradle.kts").is_file() {
            let jar_path = find_repo_jar(dir).ok_or_else(|| {
                format!(
                    "开发模式下未找到后端 JAR（请先在仓库目录执行 gradlew bootJar）：{}",
                    dir.join("build").join("libs").display()
                )
            })?;
            let runtime_opt = dir.join("runtime");
            let runtime_dir = runtime_opt.is_dir().then_some(runtime_opt);
            let java_exe = find_java_executable(runtime_dir.as_deref(), Some(dir))
                .ok_or_else(|| "未找到 JDK/JRE 21，请配置 JAVA_HOME 或保留 ../.tools/jdk21".to_string())?;
            let logs_dir = dir.join("target").join("logs");
            return Ok(LaunchLayout {
                mode: "DEV_REPO",
                work_dir: dir.to_path_buf(),
                jar_path,
                java_exe,
                runtime_dir,
                data_dir: None,
                template_db: None,
                launcher_log: logs_dir.join("launcher.log"),
                logs_dir,
            });
        }
        probe = dir.parent();
    }

    Err(format!(
        "未找到择栖核心程序 app/zeqi.jar（当前目录: {}），请重新解压完整分发包。",
        exe_dir.display()
    ))
}

#[cfg(test)]
mod tests {
    use std::fs;

    use super::find_repo_jar;

    #[test]
    fn find_repo_jar_prefers_current_crate_version_over_older_jars() {
        let tmp = std::env::temp_dir().join(format!("zeqi-jar-test-{}", std::process::id()));
        let libs = tmp.join("build").join("libs");
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&libs).expect("create libs");
        fs::write(libs.join("zeqi-1.0.0.jar"), b"old").expect("write old jar");
        let expected_name = format!("zeqi-{}.jar", env!("CARGO_PKG_VERSION"));
        fs::write(libs.join(&expected_name), b"new").expect("write current jar");
        fs::write(libs.join("zeqi-9.9.9-plain.jar"), b"plain").expect("write plain jar");

        let found = find_repo_jar(&tmp).expect("should find jar");
        assert_eq!(found.file_name().and_then(|n| n.to_str()), Some(expected_name.as_str()));
        let _ = fs::remove_dir_all(&tmp);
    }
}
