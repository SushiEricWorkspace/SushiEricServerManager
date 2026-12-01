"""停止中sessionの既存importを条件式から一貫して使う。"""
from pathlib import Path
import unittest


class OfflineImportsTest(unittest.TestCase):
    def test_validator_calls_use_imported_name(self):
        source = Path(__file__).parents[2] / 'main/kotlin/io/github/sushiericworkspace/sushiericservermanager/communication/managed/ManagedOfflineSession.kt'
        body = source.read_text(encoding='utf-8').split('internal class ManagedOfflineSession', 1)[1]
        self.assertEqual(0, body.count('io.github.sushiericworkspace.sushiericservermanager.editor.store.StorePathValidator'))
