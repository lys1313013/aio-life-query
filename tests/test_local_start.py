"""Exercise the local launcher without Docker, a database or a real service key."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class LocalStartTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        shutil.copy2(Path(__file__).resolve().parents[1] / 'start.sh', self.root)
        tools = self.root / 'bin'
        tools.mkdir()
        self.env = dict(PATH=f'{tools}:{os.environ["PATH"]}', JAVA_HOME=str(self.root),
                        AIO_LIFE_QUERY_ACCESS_SERVICE_KEY='fixture-' * 5,
                        SERVER_PORT='50123', AIO_LIFE_REDIS_PORT='56379')
        (self.root / '.env.local').write_text(
            "IGNORED=$(touch evaluated)\n"
            "AIO_QUERY_DATABASE_URL='postgresql://user:pass@host.docker.internal:5432/test?sslmode=disable' # test\n"
            'AIO_QUERY_REDIS_PASSWORD="fixture # $(touch evaluated)"\n')
        self.tool('docker', 'touch used-docker; exit 1')
        self.tool('javac', 'echo javac 21.0.1')
        self.tool('curl', """echo '{"status":"UP"}'""")
        self.tool('mvn', '''
echo "$*" > build
exit "${BUILD_STATUS:-0}"
''')
        self.tool('java', '''
printf '%s\\n' "$@" "$AIO_QUERY_DATABASE_URL" "$AIO_QUERY_ACCESS_URL" "$SERVER_PORT" \
    "$AIO_QUERY_REDIS_PORT" "$AIO_QUERY_REDIS_PASSWORD" "$AIO_QUERY_SERVICE_KEY" > launched
exit 17
''')

    def tool(self, name, body):
        path = self.root / 'bin' / name
        path.write_text('#!/bin/bash\nset -eu\n' + body + '\n')
        path.chmod(0o700)

    def launch(self, status, **overrides):
        result = subprocess.run([self.root / 'start.sh'], env=dict(self.env, **overrides),
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, status, result.stdout + result.stderr)
        for path in ['used-docker', 'evaluated', '.cache/local-running']:
            self.assertFalse((self.root / path).exists(), path)
        self.assertNotIn('user:pass', result.stdout + result.stderr)
        self.assertNotIn(self.env['AIO_LIFE_QUERY_ACCESS_SERVICE_KEY'], result.stdout + result.stderr)

    def test_native_build_and_host_config(self):
        self.launch(17)
        args = (self.root / 'build').read_text().split()
        self.assertIn('-Plocal-start', args)
        self.assertLess(args.index('clean'), args.index('package'))
        self.assertEqual((self.root / 'launched').read_text().splitlines(), [
            '-jar', str(self.root / '.cache/local-build/aio-life-query.jar'),
            'postgresql://user:pass@127.0.0.1:5432/test?sslmode=disable',
            'http://127.0.0.1:50123/api/internal/query/access/check-token', '45680',
            '56379', 'fixture # $(touch evaluated)', self.env['AIO_LIFE_QUERY_ACCESS_SERVICE_KEY']])

    def test_exported_settings_win(self):
        self.launch(17, AIO_QUERY_DATABASE_URL='postgresql://user:pass@db/test',
                    AIO_QUERY_REDIS_PASSWORD='', AIO_QUERY_SERVICE_KEY='x' * 32)
        args = (self.root / 'launched').read_text().splitlines()
        self.assertEqual(args[2], 'postgresql://user:pass@db/test')
        self.assertEqual(args[-2:], ['', 'x' * 32])

    def test_build_failure_never_runs_old_jar(self):
        jar = self.root / '.cache/local-build/aio-life-query.jar'
        jar.parent.mkdir(parents=True)
        jar.write_text('stale')
        self.launch(42, BUILD_STATUS='42')
        self.assertFalse((self.root / 'launched').exists())

    def test_existing_launcher_keeps_its_lock(self):
        lock = self.root / '.cache/local-running'
        lock.mkdir(parents=True)
        result = subprocess.run([self.root / 'start.sh'], env=self.env, capture_output=True, timeout=10)
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue(lock.is_dir())
        self.assertFalse((self.root / 'build').exists())
        self.assertFalse((self.root / 'used-docker').exists())
