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
print('Sandbox configuration, permissions and terminal code passed')
