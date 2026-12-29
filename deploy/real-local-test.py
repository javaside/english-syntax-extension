"""Exercise only the interactive commands in an empty sandbox, never the real checkout."""
import hashlib, os, pathlib, pty, re, select, shutil, tempfile

idea = pathlib.Path('.run/Syntax_Server.run.xml').read_text()
local = pathlib.Path('syntax-api/src/main/resources/application-local.properties').read_text()
assert 'local-console.directory=../.real-local' in idea
for text in (idea, local):
    assert re.findall(r'\.real-local/([\w.-]+\.properties)', text) == ['idea.properties', 'github.properties']

with tempfile.TemporaryDirectory(dir='.') as root:
    folder = pathlib.Path(root) / 'deploy'
    folder.mkdir()
    script = folder / 'real-local.sh'
    shutil.copyfile('deploy/real-local.sh', script)
    private = folder.parent / '.real-local'
    challenge = private / 'challenge'

    def run(command):
        pid, fd = pty.fork()
        if not pid:
            os.execve('/bin/bash', ['bash', str(script), command], {'PATH': os.environ['PATH']})
        output = b''
        try:
            while select.select([fd], [], [], 4)[0]:
                try:
                    part = os.read(fd, 4096)
                except OSError:
                    break
                if not part:
                    break
                output += part
        finally:
            os.close(fd)
        return os.waitpid(pid, 0)[1], output

    for command in ('init', 'official'):
        assert run(command)[0] != 0 and not private.exists()
    previous = None
    for _ in range(2):
        status, output = run('code')
        assert status == 0 and list(private.iterdir()) == [challenge]
        assert private.stat().st_mode & 0o777 == 0o700
        assert challenge.stat().st_mode & 0o777 == 0o600
        code = re.search(rb'[0-9a-f]{24}', output)[0]
        assert code != previous
        previous = code
        data = challenge.read_bytes()
        assert code not in data and data.endswith(hashlib.sha256(code).hexdigest().encode())
    challenge.chmod(0o644)
    assert run('code')[0] != 0 and challenge.read_bytes() == data
    challenge.unlink()
    challenge.symlink_to(script.resolve())
    assert run('code')[0] != 0 and challenge.is_symlink()
    import subprocess
    helper = pathlib.Path('deploy/local-master.py').resolve()
    def generate(volumes='\n'):
        r=subprocess.run(['python3','-I',helper],cwd=root,input=volumes.encode(),capture_output=True,env={'PATH':os.environ['PATH']})
        assert not r.stdout and not re.search(rb'[a-f0-9]{64}',r.stderr)
        return r.returncode
    challenge.unlink()
    master=private/'model-master'
    assert generate('syntaxreallocal_postgres\n')==0 and not master.exists()
    (private/'idea.properties').touch()
    assert generate()==0 and not master.exists()
    (private/'idea.properties').unlink()
    assert generate()==0 and master.stat().st_mode & 0o777==0o600
    original=master.read_bytes()
    assert re.fullmatch(rb'[a-f0-9]{64}',original) and generate()==0 and master.read_bytes()==original
    master.chmod(0o644)
    assert generate()!=0 and master.read_bytes()==original
    master.unlink()
    master.symlink_to(script.resolve())
    assert generate()!=0 and master.is_symlink()
    master.unlink()
    digest=private/'ledger-digest'
    assert digest.stat().st_mode & 0o777==0o600
    old=digest.read_bytes()
    assert generate()==0 and not master.exists() and digest.read_bytes()==old
    def bootstrap(proof,confirmation='UNUSED-INSTALLATION',**extra):
        r=subprocess.run(['python3','-I',helper,'bootstrap',confirmation],cwd=root,input=proof,capture_output=True,
                         env={'PATH':os.environ['PATH'],**extra})
        assert not r.stdout and old not in r.stderr
        return r.returncode
    assert bootstrap(b'EMPTY\n')!=0 # previously issued
    for path in private.iterdir(): path.unlink()
    for bad in (b'',b'DATA\n',b'EMPTY\nEMPTY\n'):
        assert bootstrap(bad)!=0 and not master.exists()
    assert bootstrap(b'EMPTY\n',MODELS_MASTER_KEY='')!=0
    assert bootstrap(b'EMPTY\n',QUOTA_DIGEST_KEY='x')!=0
    config=private/'idea.properties'
    config.write_text('quota.digest-key=fixture\n')
    assert bootstrap(b'EMPTY\n')!=0 and not master.exists() and config.read_text()=='quota.digest-key=fixture\n'
    config.unlink()
    assert bootstrap(b'EMPTY\n','NEVER-ISSUED')!=0 and not master.exists()
    assert bootstrap(b'EMPTY\n')==0 and master.exists() and digest.exists()
    master.unlink()
    assert bootstrap(b'EMPTY\n')!=0 and not master.exists()
print('Sandbox configuration, permissions and terminal code passed')
