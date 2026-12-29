"""Called by real-local.sh only after successful local Docker volume inventory."""
import fcntl, os, secrets, stat, sys
from pathlib import Path

volumes = sys.stdin.read().strip().splitlines()
root = Path('.real-local')
fd = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
fcntl.flock(fd, fcntl.LOCK_EX)
info = os.fstat(fd)
if info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o700:
    sys.exit(2)
name = 'model-master'
if name in os.listdir(fd):
    info = os.stat(name, dir_fd=fd, follow_symlinks=False)
    if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1
            or stat.S_IMODE(info.st_mode) != 0o600 or info.st_size != 64):
        sys.exit('请检查模型主密钥文件；不会覆盖。')
elif (volumes or set(os.listdir(fd)) - {'github.properties'} or 'MODELS_MASTER_KEY' in os.environ):
    sys.exit(0)  # Existing installation: restore externally, never invent a replacement.
else:
    key = secrets.token_hex(32)
    with os.fdopen(os.open(name, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW,
                           0o600, dir_fd=fd), 'w') as out:
        out.write(key)
        out.flush()
        os.fsync(out.fileno())
