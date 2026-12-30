use super::{
    DIRECTORY, Emit, INVALID, NativeResult, READ, code, marker, marker_name, root, same_file,
};
use lunalockbox::{
    Error, Vault,
    store::{HEAD, Store},
};
use rustix::fs::{self, AtFlags, Mode, OFlags};
use serde::Serialize;
use std::{
    fs::File,
    io::{BufWriter, Write},
};
use zeroize::Zeroize;

const UNAVAILABLE: i32 = 7;
const UNCERTAIN: i32 = 8;

fn outside_vault(dir: &File) -> NativeResult<()> {
    match fs::statat(dir, HEAD, AtFlags::SYMLINK_NOFOLLOW) {
        Err(rustix::io::Errno::NOENT) => Ok(()),
        _ => Err(INVALID),
    }
}

pub(crate) fn outside_parent(path: &str) -> NativeResult<(File, &str)> {
    let (parent, name) = path.rsplit_once('/').ok_or(INVALID)?;
    if !path.starts_with('/') || matches!(name, "" | "." | "..") || name.eq_ignore_ascii_case(HEAD)
    {
        return Err(INVALID);
    }
    let mut dir = root()?;
    outside_vault(&dir)?;
    for part in parent.split('/').filter(|part| !part.is_empty()) {
        if matches!(part, "." | "..") {
            return Err(INVALID);
        }
        dir = fs::openat(&dir, part, DIRECTORY, Mode::empty())
            .map_err(|_| UNAVAILABLE)?
            .into();
        outside_vault(&dir)?;
    }
    Ok((dir, name))
}

// Only an explicitly approved plaintext destination may be opened. No plaintext staging.
pub(crate) fn export_new(
    path: &str,
    write: impl FnOnce(&mut File) -> NativeResult<()>,
) -> NativeResult<()> {
    let (dir, name) = outside_parent(path)?;
    let directory = File::from(
        fs::openat(&dir, ".", READ | OFlags::DIRECTORY, Mode::empty()).map_err(|_| UNAVAILABLE)?,
    );
    let flags = OFlags::WRONLY | OFlags::CLOEXEC | OFlags::CREATE | OFlags::EXCL | OFlags::NOFOLLOW;
    let mut file = File::from(
        fs::openat(&dir, name, flags, Mode::RUSR | Mode::WUSR).map_err(|error| {
            if error == rustix::io::Errno::EXIST {
                code(Error::Conflict)
            } else {
                UNAVAILABLE
            }
        })?,
    );
    let visible = |file: &File| {
        let descriptor = fs::fstat(file).map_err(|_| UNAVAILABLE)?;
        let entry = fs::statat(&dir, name, AtFlags::SYMLINK_NOFOLLOW).map_err(|_| UNAVAILABLE)?;
        if descriptor.st_dev != entry.st_dev
            || descriptor.st_ino != entry.st_ino
            || entry.st_nlink != 1
            || descriptor.st_size != entry.st_size
        {
            return Err(code(Error::Conflict));
        }
        Ok(())
    };
    let result = (|| {
        visible(&file)?;
        write(&mut file)?;
        file.sync_all().map_err(|_| UNAVAILABLE)?;
        let (checked, _) = outside_parent(path)?;
        if !same_file(
            &checked.metadata().map_err(|_| UNAVAILABLE)?,
            &dir.metadata().map_err(|_| UNAVAILABLE)?,
        ) {
            return Err(code(Error::Conflict));
        }
        visible(&file)
    })();
    if let Err(error) = result {
        let _ = file.set_len(0);
        if visible(&file).is_err() || fs::unlinkat(&dir, name, AtFlags::empty()).is_err() {
            return Err(UNCERTAIN);
        }
        return Err(error);
    }
    directory.sync_all().map_err(|_| UNCERTAIN)
}

struct CheckedWriter<'a> {
    file: &'a mut File,
    emit: &'a Emit<'a>,
}

impl Write for CheckedWriter<'_> {
    fn write(&mut self, data: &[u8]) -> std::io::Result<usize> {
        (self.emit)(&[], 0).map_err(|_| std::io::ErrorKind::Other)?;
        self.file.write(data)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.file.flush()
    }
}

pub(crate) fn export_tags(
    vault: &Vault<impl Store>,
    fields: &[&str],
    emit: &Emit,
) -> NativeResult<i64> {
    #[derive(Serialize)]
    struct Row<'a> {
        path: &'a str,
        tags: Vec<&'a str>,
    }
    let [target] = fields else {
        return Err(INVALID);
    };
    let mut count = 0;
    emit(&[], 0)?;
    export_new(target, |out| {
        let mut writer = BufWriter::new(CheckedWriter { file: out, emit });
        let result = (|| {
            for file in vault.files().map_err(code)? {
                emit(&[], 0)?;
                let path = file.path();
                let tags = vault.tags(path).map_err(code)?;
                if file.size() == 0
                    && path.contains('/')
                    && marker_name(path)
                    && marker(path, &tags)
                {
                    continue;
                }
                serde_json::to_writer(&mut writer, &Row { path, tags }).map_err(|_| UNAVAILABLE)?;
                writer.write_all(b"\n").map_err(|_| UNAVAILABLE)?;
                count += 1;
            }
            writer.flush().map_err(|_| UNAVAILABLE)?;
            emit(&[], 0)
        })();
        if let (_, Ok(mut buffer)) = writer.into_parts() {
            buffer.zeroize();
        }
        result
    })?;
    Ok(count)
}
