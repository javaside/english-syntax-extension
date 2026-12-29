"""Exercise only the interactive commands in an empty sandbox, never the real checkout."""
import base64, hashlib, os, pathlib, pty, re, select, shutil, tempfile

idea = pathlib.Path('.run/Syntax_Server.run.xml').read_text()
assert '../.real-local/official.properties' in idea and 'local-console.directory=../.real-local' in idea
assert './.real-local/official.properties' in pathlib.Path('syntax-api/src/main/resources/application-local.properties').read_text()

with tempfile.TemporaryDirectory(dir='.') as root:
    folder = pathlib.Path(root) / 'deploy'
    folder.mkdir()
    script = folder / 'real-local.sh'
    shutil.copyfile('deploy/real-local.sh', script)
    private = folder.parent / '.real-local'
    settings = private / 'official.properties'

    def run(command, *answers):
        pid, fd = pty.fork()
        if not pid:
            os.execve('/bin/bash', ['bash', str(script), command], {'PATH': os.environ['PATH']})
        output = b''
        pending = list(answers)
        try:
            while select.select([fd], [], [], 4)[0]:
                try:
                    part = os.read(fd, 4096)
                except OSError:
                    break
                if not part:
                    break
                output += part
                if output.endswith(b': ') and pending:
                    os.write(fd, pending.pop(0) + b'\n')
        finally:
            os.close(fd)
        return os.waitpid(pid, 0)[1], output

    for key in [b'fake-only-A', b'fake-only-B']:
        status, output = run('official', b'42', key)
        assert status == 0 and key not in output
        assert private.stat().st_mode & 0o777 == 0o700
        assert settings.stat().st_mode & 0o777 == 0o600
        text = settings.read_bytes()
        assert key in text and b'local-console.github-id=42\n' in text
        assert b'quota.limits=60,120,120,4,8,8' in text
        current = base64.b64decode(re.search(rb'quota.digest-key=(.*)', text)[1], validate=True)
        assert len(current) == 32
        if key.endswith(b'A'):
            digest = current
        else:
            assert current == digest and b'fake-only-A' not in text
    assert run('official', b'042', b'bad')[0] != 0
    assert run('official', b'42', b'${bad}')[0] != 0
    assert settings.read_bytes() == text
    status, output = run('code')
    assert status == 0
    code = re.search(rb'[0-9a-f]{24}', output)[0]
    data = (private / 'challenge').read_bytes()
    assert code not in data and data.endswith(hashlib.sha256(code).hexdigest().encode())
    settings.unlink()
    settings.symlink_to(private.resolve() / 'challenge')
    assert run('official', b'42', b'fake')[0] != 0
    assert (private / 'challenge').read_bytes() == data
print('Sandbox configuration, rotation, permissions and terminal code passed')
