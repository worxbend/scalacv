import re
import unittest

import support  # noqa: F401 -- puts ci/ on sys.path
from release_modules import ARTIFACTS, ROOT


class ConsumerSmokeTest(unittest.TestCase):
    def test_run_sh_fetches_exactly_the_published_artifacts(self):
        script = (ROOT / "ci" / "consumer-smoke" / "run.sh").read_text()
        fetched = set(re.findall(r'"com\.worxbend:([^:"]+):\$VERSION"', script))
        self.assertEqual(set(ARTIFACTS.values()), fetched)


if __name__ == "__main__":
    unittest.main()
