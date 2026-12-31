"""Offline regression tests for the runtime image cache gate."""
import json
from pathlib import Path
import sys
from unittest.mock import patch
import runpy
import unittest

gate = runpy.run_path(str(Path(__file__).with_name('runtime_cache.py')))
verify = gate['verify']
APK = '#7 [runtime  3/10] RUN apk upgrade --no-cache     && addgroup -S repoguard\n'


class RuntimeCacheTest(unittest.TestCase):
    def test_interleaved_resume_repeats_the_same_header(self):
        verify(APK + '#7 ...\n#8 CACHED\n' + APK + '#7 DONE 2.1s\n', False)
        verify('#7 [2/5] RUN apk upgrade --no-cache\n#7 CACHED\n', True)

    def test_verification_artifact_requires_both_builds_and_carries_the_image_identity(self):
        for component in ('backend', 'frontend'):
            with patch.object(sys, 'argv', ['runtime_cache.py', component]), \
                    patch.object(Path, 'read_text', side_effect=[
                        APK + '#7 CACHED\n', APK + '#7 DONE 2s\n', APK + '#7 CACHED\n', APK + '#7 CACHED\n'
                    ]), patch('subprocess.check_output', return_value='sha256:example\n') as inspect, \
                    patch.object(Path, 'write_text', autospec=True) as write:
                gate['main']()
                self.assertEqual('repoguard/' + component + ':pr-runtime', inspect.call_args.args[0][-1])
                path, payload = write.call_args.args
                self.assertEqual(Path(component + '-runtime-cache-verification.json'), path)
                self.assertEqual(dict(state='verified', runtimeStage='runtime', baselineCacheHit=True,
                                      filteredRuntimeExecuted=True, imageId='sha256:example'), json.loads(payload))
                with self.assertRaises(ValueError):
                    gate['main']()
                write.assert_called_once()
                inspect.assert_called_once()

    def test_missing_ambiguous_and_contradictory_evidence_is_rejected(self):
        for text in ('#7 DONE\n', APK + '#70 DONE\n', APK + '#7 CACHED\n',
                     APK + APK.replace('#7', '#8') + '#7 DONE\n',
                     APK + APK.replace('3/10', '4/10') + '#7 DONE\n',
                     APK + '#7 CACHED\n#7 DONE 2s\n', APK + '#7 ERROR: aborted\n#7 DONE\n'):
            with self.subTest(text=text), self.assertRaises(ValueError):
                verify(text, False)
        for line in ('#7 DONE 0.1s', '#7 CACHED invalid', '#7 CACHED\n#7 DONE'):
            with self.subTest(line=line), self.assertRaises(ValueError):
                verify(APK + line + '\n', True)


if __name__ == '__main__':
    unittest.main()
