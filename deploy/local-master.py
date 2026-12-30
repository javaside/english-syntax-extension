"""Private file issuance only. The shell owns Docker verification and upgrade authorization."""
import fcntl, os, secrets, stat, sys

root = '.real-local'
fd = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
fcntl.flock(fd, fcntl.LOCK_EX)
info = os.fstat(fd)
if info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o700:
    sys.exit(2)
files = set(os.listdir(fd))
master, digest = 'model-master', 'ledger-digest'
marker = 'keys-issued'
for name, size in ((master,64),(digest,32)):
    if name not in files:
        continue
    info = os.stat(name, dir_fd=fd, follow_symlinks=False)
    if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1
            or stat.S_IMODE(info.st_mode) != 0o600 or info.st_size != size):
        sys.exit('请检查原密钥文件；不会覆盖。')

# Never overwrite non-generated properties, even during an ordinary infra refresh.
for name, allowed in [('idea.properties',{'spring.datasource.password','spring.data.redis.password'}),
                      ('github.properties',{'login.github.id','login.github.secret'})]:
    if name not in files:
        continue
    meta = os.stat(name,dir_fd=fd,follow_symlinks=False)
    if not stat.S_ISREG(meta.st_mode) or meta.st_nlink != 1 or meta.st_uid != os.getuid():
        sys.exit(2)
    with os.fdopen(os.open(name,os.O_RDONLY|os.O_NOFOLLOW,dir_fd=fd),'rb') as stream:
        for line in stream:
            if line.partition(b'=')[0].decode('ascii','replace') not in allowed or b'\\' in line:
                sys.exit('检测到非标准私有配置，请先备份并核对原密钥。')

external = any(k.upper().replace('_','') in {'MODELSMASTERKEY','QUOTADIGESTKEY','SPRINGAPPLICATIONJSON',
               'SPRINGCONFIGLOCATION','SPRINGCONFIGADDITIONALLOCATION','JAVATOOLOPTIONS',
               'JDKJAVAOPTIONS','JAVAOPTIONS'} for k in os.environ)
evidence = sys.stdin.read()
if sys.argv[1:] in (['preflight'],['bootstrap','UNUSED-INSTALLATION']):
    for name in files:
        meta = os.stat(name, dir_fd=fd, follow_symlinks=False)
        if (not stat.S_ISREG(meta.st_mode) or meta.st_nlink != 1 or meta.st_uid != os.getuid()
                or stat.S_IMODE(meta.st_mode) != 0o600):
            sys.exit(2)
    if external or files - {'db','cache.conf','idea.properties','github.properties','github','challenge'}:
        sys.exit('存在密钥、历史标记或未知配置；请恢复原件，不可重新发放。')
    if sys.argv[1]=='preflight':
        sys.exit(0)
    if evidence != 'EMPTY\n':
        sys.exit('数据库未确认未使用；禁止发放。')
elif sys.argv[1:]:
    sys.exit(2)
elif external or evidence.strip() or files - {'github.properties'}:
    sys.exit(0)

def create(name,value):
    with os.fdopen(os.open(name, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW,
                           0o600, dir_fd=fd), 'wb') as out:
        out.write(value)
        out.flush()
        os.fsync(out.fileno())
    os.fsync(fd)

create(marker,b'1')
create(digest,secrets.token_bytes(32))
create(master,secrets.token_hex(32).encode('ascii'))
