import hashlib
import io
import json
import os
import re
import sys
import tempfile
import unittest
import urllib.error
from pathlib import Path
from unittest.mock import patch

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'scripts'))
from prepare_distribution import adapter_metadata
from release_common import download, latest_beta
from package_maa_python import build
from host_fingerprint import host_digest
from publish_distribution import compatibility

class ReleaseAutomationTests(unittest.TestCase):
    def test_asset_download_retries_server_errors_but_not_missing_assets(self):
        payload = b'verified release asset'
        item = {'browser_download_url':'https://github.com/example/release.zip',
                'digest':'sha256:'+hashlib.sha256(payload).hexdigest(), 'size':len(payload)}
        with tempfile.TemporaryDirectory() as temp:
            target = Path(temp)/'release.zip'
            server_error = urllib.error.HTTPError(item['browser_download_url'], 500, 'server error', {}, None)
            with patch('release_common.urllib.request.urlopen', side_effect=[server_error, io.BytesIO(payload)]) as open_url, \
                 patch('release_common.time.sleep') as sleep:
                self.assertEqual(download(item, target).read_bytes(), payload)
                self.assertEqual(open_url.call_count, 2)
                sleep.assert_called_once_with(2)
            server_error.close()
            self.assertFalse((Path(temp)/'release.zip.part').exists())
            target.unlink()
            missing = urllib.error.HTTPError(item['browser_download_url'], 404, 'not found', {}, None)
            with patch('release_common.urllib.request.urlopen', side_effect=missing) as open_url, \
                 patch('release_common.time.sleep') as sleep:
                with self.assertRaises(urllib.error.HTTPError): download(item, target)
                open_url.assert_called_once()
                sleep.assert_not_called()
            missing.close()

    def test_latest_beta_includes_newer_stable_and_ignores_old_calendar_version(self):
        releases=[{'tag_name':tag,'published_at':at,'draft':False} for tag,at in [
            ('2025.2.1','2025-02-01T00:00:00Z'),('v4.1.6-alpha.5','2026-09-09T00:00:00Z'),
            ('v4.1.6','2026-09-10T00:00:00Z'),('v4.2.0-nightly','2026-09-11T00:00:00Z')]]
        self.assertEqual(latest_beta(releases)['tag_name'],'v4.1.6')
    def test_unchanged_interface_preserves_version_and_compatibility_start(self):
        baseline=json.loads((ROOT/'runtime/mower_android/maa-python.json').read_text())
        code=(ROOT/'runtime/mower_android/maa_adapter.py').read_bytes()
        next_meta=adapter_metadata(code,baseline,baseline,'v0.2.9','v4.2.0','v6.19.0')
        self.assertEqual(next_meta,baseline)
    def test_changed_interface_advances_once_and_starts_new_range(self):
        baseline=json.loads((ROOT/'runtime/mower_android/maa-python.json').read_text())
        next_meta=adapter_metadata(b'changed',baseline,baseline,'v0.2.9','v4.2.0','v6.19.0')
        self.assertEqual(next_meta['version'],'1.0.1')
        self.assertEqual(next_meta['compatibility']['since_android'],'v0.2.9')
        self.assertEqual(adapter_metadata(b'changed',baseline,next_meta,'v0.2.10','v4.2.1','v6.19.1'),next_meta)
    def test_zip_is_reproducible_and_payload_matches_metadata(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp); (root/'runtime/mower_android').mkdir(parents=True)
            for name in ['maa-python.json','maa_adapter.py']:
                (root/'runtime/mower_android'/name).write_bytes((ROOT/'runtime/mower_android'/name).read_bytes())
            first=build(root).read_bytes(); second=build(root).read_bytes()
            self.assertEqual(first,second)
    def test_only_resource_and_version_bumps_do_not_change_host_identity(self):
        baseline=host_digest(ROOT)
        real=Path.read_bytes
        def read(path):
            data=real(path)
            if path.name=='build.gradle.kts': data=data.replace(b'versionCode = 15',b'versionCode = 500')
            if path.name=='maa_adapter.py' or 'jniLibs' in path.parts: return b'changed generated or hot-update bytes'
            return data
        with patch.object(Path,'read_bytes',read): self.assertEqual(host_digest(ROOT),baseline)
        self.assertNotEqual(host_digest(ROOT,b'new-dependency==1.0'),baseline)
    def test_bundled_release_notes_change_host_identity(self):
        baseline = host_digest(ROOT)
        real = Path.read_bytes
        def read(path):
            data = real(path)
            if path == ROOT/'docs/android-release-notes.md':
                return data + b'\n- New APK announcement.\n'
            return data
        with patch.object(Path, 'read_bytes', read):
            self.assertNotEqual(host_digest(ROOT), baseline)

    def test_release_page_closes_range_at_next_interface_change(self):
        adapter=json.loads((ROOT/'runtime/mower_android/maa-python.json').read_text())
        meta={'maa_python':adapter,'bundled':{'mower':{'tag':'v4.1.6-alpha.5'},'maa':{'tag':'v6.17.5'}}}
        self.assertIn('下一次 Python',compatibility(meta))
        self.assertIn('至 v0.2.9 之前',compatibility(meta,'v0.2.9'))


class SnapshotTests(unittest.TestCase):
    def test_resource_only_snapshot_and_unchanged_snapshot(self, previous_version="0.2.0", previous_code=15, source_version="0.2.18"):
        import prepare_distribution as prepare
        import shutil
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp)
            for name in ['scripts/bundled-release.json','android/app/build.gradle.kts','runtime/mower_android/maa-python.json','runtime/mower_android/maa_adapter.py']:
                p=root/name;p.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(ROOT/name,p)
            gradle=root/'android/app/build.gradle.kts'
            gradle.write_text(re.sub(r'versionCode = \d+', 'versionCode = 15', gradle.read_text()))
            if source_version:
                gradle.write_text(re.sub(r'versionName = "[^"]+"', f'versionName = "{source_version}"', gradle.read_text()))
            baseline=json.loads((root/'scripts/bundled-release.json').read_text())
            adapter=json.loads((root/'runtime/mower_android/maa-python.json').read_text())
            previous={'apk':{'version':previous_version,'version_code':previous_code,'host_sha256':'a'*64,'host_version_code':15},'maa_python':adapter,'bundled':baseline}
            previous_file=root/'previous.json'
            beta_file=root/'previous-beta.json';beta_file.write_text(json.dumps(previous))
            if '-dev.' in previous_version:
                previous['bundled'] = json.loads(json.dumps(baseline))
                previous['bundled']['mower']['tag'] += '.g12345678'
            previous_file.write_text(json.dumps(previous))
            def asset(name): return {'name':name,'digest':'sha256:'+'b'*64,'size':10,'browser_download_url':'https://github.com/example/release.zip'}
            def release(tag,assets): return {'tag_name':tag,'published_at':'2026-09-11T00:00:00Z','assets':assets}
            mower=release(baseline['mower']['tag'],[])
            maa=release(baseline['maa']['tag'],[asset('MAAComponent-'+baseline['maa']['tag']+'-android-arm64.tar.gz')])
            android=release(previous_version if '-dev.' in previous_version else 'v0.2.0',[asset('android-release.json')])
            responses={prepare.MOWER_REPO:[mower],prepare.MAA_REPO:[maa],prepare.ANDROID_REPO:[android]}
            if '-dev.' in previous_version: responses[prepare.ANDROID_REPO].append(release('v0.2.17',[asset('android-release.json')]))
            with patch.object(prepare,'ROOT',root),patch.object(prepare,'releases',side_effect=lambda repo: responses[repo]),patch.object(prepare,'download',side_effect=lambda item,target,*args: beta_file if target.name == 'previous-beta-release.json' else previous_file),patch.object(prepare,'host_digest',return_value='a'*64):
                same=prepare.plan(publish=True, mower_channel='beta')
                self.assertFalse(same['publish']);self.assertFalse(same['host_update'])
                maa['tag_name']='v6.17.6';maa['assets']=[asset('MAAComponent-v6.17.6-android-arm64.tar.gz')]
                changed=prepare.plan(publish=True, mower_channel='beta')
                self.assertTrue(changed['publish']);self.assertFalse(changed['host_update'])
                self.assertEqual(changed['host_version_code'],15)
                self.assertEqual(changed['version_code'],previous_code+1)
                if '-dev.' in previous_version: self.assertEqual(changed['version'], '0.2.19')
                self.assertEqual(changed['adapter']['sha256'],adapter['sha256'])
                self.assertFalse((root/'android/app/src/main/assets').exists())
                prepare.apply(metadata_only=True)
                self.assertTrue((root/'android/app/src/main/assets/host-build.json').is_file())


    def test_applied_development_version_can_be_planned_again(self):
        self.test_resource_only_snapshot_and_unchanged_snapshot(previous_version='0.2.18-dev.34', previous_code=34, source_version='0.2.18-dev.34')

    def test_beta_continues_after_a_development_release(self):
        self.test_resource_only_snapshot_and_unchanged_snapshot(previous_version='0.2.18-dev.34', previous_code=34)


class OfficialMowerReleaseTests(unittest.TestCase):
    def test_official_archive_is_preferred_and_applied_with_its_dependencies(self, format=1, channel="beta", dispatched=False):
        import prepare_distribution as prepare
        import shutil
        import zipfile
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp)
            for name in ['scripts/bundled-release.json','android/app/build.gradle.kts','runtime/mower_android/maa-python.json','runtime/mower_android/maa_adapter.py','UPSTREAM.json']:
                target=root/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(ROOT/name,target)
            baseline=json.loads((root/'scripts/bundled-release.json').read_text())
            tag = 'v4.1.6-alpha.17' if dispatched else baseline['mower']['tag']
            if channel in ('alpha', 'dev'):
                tag += '.gaaaaaaaa'
            version=tag.removeprefix('v')
            meta={'kind':'mower-android','format':1,'platform':'android','arch':'arm64','runtime_api':1,'python':'3.12','version':version,'revision':'a'*40}
            payload = b'official compressed runtime fixture'
            if format == 2:
                meta.update(format=2, min_apk=29, runtime={'file':'python-runtime.zip.xz', 'sha256':hashlib.sha256(payload).hexdigest(), 'unpacked_size':1024})
            archive=root/'official.zip'
            with zipfile.ZipFile(archive,'w') as z:
                for name,data in {
                    'mower-android.json':json.dumps(meta),
                    'mower/server.py':'# official server',
                    'mower/arknights_mower/__init__.py':f'__version__ = "{version}"',
                    'mower/ui/dist/index.html':'<html>official UI</html>',
                    'mower/requirements.txt':'Flask==3.0.3\n',
                    'mower/CHANGELOG.md':'new release notes',
                }.items():z.writestr(name,data)
                if format == 2: z.writestr('python-runtime.zip.xz', payload)
            def item(name):return {'name':name,'digest':'sha256:'+'b'*64,'size':10,'browser_download_url':'https://github.com/example/archive'}
            mower={'tag_name':tag,'published_at':'2026-09-15T00:00:00Z','assets':[item(f'arknights-mower_{version}_android_arm64.zip')]}
            maa={'tag_name':'v6.18.0-beta.1','published_at':'2026-09-15T00:00:00Z','assets':[item('MAAComponent-v6.18.0-beta.1-android-arm64.tar.gz')]}
            responses={prepare.MOWER_REPO:[mower],prepare.MAA_REPO:[maa],prepare.ANDROID_REPO:[]}
            old=root/'runtime/arknights_mower/old.py';old.parent.mkdir(parents=True);old.write_text('# obsolete')
            config=root/'runtime/mower-data/conf.yml';config.parent.mkdir();config.write_text('keep configuration')
            event = 'repository_dispatch' if dispatched else 'workflow_dispatch'
            if dispatched:
                responses[prepare.MOWER_REPO] = [dict(mower, tag_name='v4.1.6-alpha.18')]
            with (
                patch.object(prepare, 'ROOT', root),
                patch.object(prepare, 'releases', side_effect=lambda repo: responses[repo]),
                patch.object(prepare, 'nightly_release', return_value=mower) as nightly,
                patch('release_common.get_json', return_value=mower) as request,
                patch.dict(os.environ, {'GITHUB_EVENT_NAME': event, 'MOWER_RELEASE_TAG': tag if dispatched else ''}),
                patch.object(prepare, 'download', return_value=archive),
                patch.object(prepare, 'host_digest', return_value='a'*64) as fingerprint,
            ):
                if dispatched:
                    plan = prepare.plan(publish=True)
                    nightly.assert_not_called()
                    request.assert_called_once_with(f'https://api.github.com/repos/{prepare.MOWER_REPO}/releases/tags/{tag}')
                    self.assertEqual(plan['bundled']['mower']['tag'], tag)
                    self.assertEqual(plan['bundled']['mower']['asset']['name'], f'arknights-mower_{version}_android_arm64.zip')
                else:
                    plan = prepare.plan(publish=True) if channel == 'alpha' else prepare.plan(publish=True, mower_channel=channel)
                    request.assert_not_called()
                self.assertEqual(plan['channel'], channel)
                self.assertEqual('-dev.' in plan['version'], channel == 'dev')
                self.assertTrue(plan['publish'])
                self.assertEqual(plan['bundled']['mower']['source'],'release')
                fingerprint.assert_called_once_with(root,b'<mower-managed-runtime>' if format == 2 else b'Flask==3.0.3\n')
                prepare.apply()
                runtime = root/'artifacts/upstream-python-runtime.zip.xz'
                if format == 2: self.assertEqual(runtime.read_bytes(), payload)
                else: self.assertFalse(runtime.exists())
                self.assertFalse(old.exists())
                self.assertEqual((root/'runtime/requirements.in').read_text(),'Flask==3.0.3\n')
                self.assertEqual((root/'runtime/ui/dist/index.html').read_text(),'<html>official UI</html>')
                self.assertEqual(config.read_text(),'keep configuration')
                self.assertTrue((root/'runtime/mower_android/maa_adapter.py').is_file())
                self.assertEqual(json.loads((root/'UPSTREAM.json').read_text())['mower']['commit'],'a'*40)
                if channel in ('alpha', 'dev'):
                    with patch('mower_android.mower_package.inspect', return_value={**meta, 'revision':'b'*40}):
                        with self.assertRaisesRegex(ValueError, 'Nightly revision'):
                            prepare.apply()
                mower['assets']=[]
                if not dispatched: mower['tag_name']='v4.2.0-alpha.1'
                with self.assertRaisesRegex(ValueError,'has not published'):
                    prepare.plan(publish=True, mower_channel=channel)

    def test_dispatch_checks_last_regular_apk_before_publishing(self):
        import prepare_distribution as prepare
        import zipfile

        tag = 'v4.1.6-alpha.17'
        def release(version, name):
            return {'tag_name': version, 'published_at': '2026-12-01T00:00:00Z', 'assets': [
                {'name': name, 'digest': 'sha256:' + 'b'*64}
            ]}

        mower = release(tag, 'arknights-mower_4.1.6-alpha.17_android_arm64.zip')
        maa = release('v6.23.5', 'MAAComponent-v6.23.5-android-arm64.tar.gz')
        regular = release('v0.2.28', 'android-release.json')
        dev = release('v0.2.29-dev.49', 'android-release.json')
        android = [regular]
        sources = {prepare.ANDROID_REPO: android, prepare.MAA_REPO: [maa]}
        env = {'GITHUB_EVENT_NAME': 'repository_dispatch', 'MOWER_RELEASE_TAG': tag}
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive = root/'mower.zip'
            with zipfile.ZipFile(archive, 'w') as z:
                z.writestr('mower-android.json', json.dumps({'format': 2, 'revision': 'a' * 40}))
            def download(item, target, *args):
                if item['name'] == 'android-release.json':
                    return root/target.name
                return archive

            def descriptor(version, core, code):
                return {
                    'apk': {'version': version, 'version_code': code},
                    'bundled': {'mower': {'tag': core}, 'maa': {'tag': maa['tag_name']}},
                    'maa_python': json.loads((ROOT/'runtime/mower_android/maa-python.json').read_text()),
                }

            for name in ('scripts/bundled-release.json', 'android/app/build.gradle.kts',
                         'runtime/mower_android/maa-python.json', 'runtime/mower_android/maa_adapter.py'):
                (root/name).parent.mkdir(parents=True, exist_ok=True)
                (root/name).write_bytes((ROOT/name).read_bytes())
            with (
                patch.dict(os.environ, env),
                patch.object(prepare, 'ROOT', root),
                patch.object(prepare, 'mower_release_by_tag', return_value=mower),
                patch.object(prepare, 'releases', side_effect=sources.__getitem__),
                patch.object(prepare, 'download', side_effect=download),
                patch.object(prepare, 'host_digest', return_value='a'*64),
            ):
                latest = root/'previous-release.json'
                latest.write_text(json.dumps(descriptor('0.2.28', 'v4.1.6-alpha.16.ge88bb76f', 48)))
                planned = prepare.plan(publish=True)
                self.assertEqual(planned['tag'], 'v0.2.29')
                self.assertTrue(planned['publish'])
                current = descriptor('0.2.28', tag, 48)
                current['maa_python'] = planned['adapter']
                latest.write_text(json.dumps(current))
                self.assertFalse(prepare.plan(publish=True)['publish'])

                latest.write_text(json.dumps(descriptor('0.2.28', tag + '.gbbbbbbbb', 48)))
                with self.assertRaisesRegex(ValueError, 'Nightly revision'):
                    prepare.plan(publish=True)
                latest.write_text(json.dumps(descriptor('0.2.28', tag + '.gaaaaaaaa', 48)))
                self.assertTrue(prepare.plan(publish=True)['publish'])

                android.append(dev)
                latest.write_text(json.dumps(descriptor('0.2.29-dev.49', 'v4.1.6-alpha.16.g12345678', 49)))
                (root/'previous-beta-release.json').write_text('{}')
                with self.assertRaisesRegex(ValueError, 'Cannot determine'):
                    prepare.plan(publish=True)
                for newer in ('v4.1.6-alpha.18', 'v4.1.6', 'v4.1.6-alpha.18.g12345678'):
                    with self.subTest(newer=newer):
                        (root/'previous-beta-release.json').write_text(json.dumps(descriptor('0.2.28', newer, 48)))
                        with self.assertRaisesRegex(ValueError, 'older than'):
                            prepare.plan(publish=True)

    def test_dispatch_pins_the_requested_release_through_apply(self):
        self.test_official_archive_is_preferred_and_applied_with_its_dependencies(format=2, dispatched=True)

    def test_dispatch_requires_the_tagged_archive_even_for_the_bootstrap_release(self):
        import prepare_distribution as prepare
        baseline = json.loads((ROOT/'scripts/bundled-release.json').read_text())
        tag = baseline['mower']['tag']
        env = {'GITHUB_EVENT_NAME': 'repository_dispatch', 'MOWER_RELEASE_TAG': tag}
        with (
            patch.dict(os.environ, env),
            patch('release_common.get_json', return_value={'tag_name': tag, 'assets': []}),
            patch.object(prepare, 'releases', side_effect=AssertionError('unexpected release lookup')),
            self.assertRaisesRegex(ValueError, 'has not published arknights-mower_'),
        ):
            prepare.plan(publish=True)

    def test_dispatch_rejects_invalid_tags_and_unavailable_releases(self):
        import prepare_distribution as prepare
        tag = 'v4.1.6-alpha.17'
        with patch.dict(os.environ, {'GITHUB_EVENT_NAME': 'repository_dispatch'}), \
             patch.object(prepare, 'nightly_release') as nightly, \
             patch('release_common.get_json') as request:
            for invalid in ('', 'main', '4.1.6', tag + '.ge88bb76f'):
                with self.subTest(tag=invalid), patch.dict(os.environ, MOWER_RELEASE_TAG=invalid):
                    with self.assertRaisesRegex(ValueError, 'Mower release tag'):
                        prepare.plan(publish=True)
            request.assert_not_called()
            for release in ({'tag_name': tag, 'draft': True}, {'tag_name': 'v4.1.6-alpha.18'}):
                with self.subTest(release=release), patch.dict(os.environ, MOWER_RELEASE_TAG=tag):
                    request.return_value = release
                    with self.assertRaisesRegex(ValueError, 'unavailable'):
                        prepare.plan(publish=True)
            nightly.assert_not_called()

    def test_default_release_bundles_published_alpha_with_a_regular_apk_version(self):
        self.test_official_archive_is_preferred_and_applied_with_its_dependencies(format=2, channel='alpha')

    def test_nightly_runtime_is_pinned_and_reused(self):
        self.test_official_archive_is_preferred_and_applied_with_its_dependencies(format=2, channel='dev')

    def test_full_runtime_is_reused_without_changing_the_host_fingerprint(self):
        self.test_official_archive_is_preferred_and_applied_with_its_dependencies(format=2)



class DevelopmentReleaseTests(unittest.TestCase):
    def test_automatic_events_cannot_resolve_or_publish_development(self):
        from prepare_distribution import plan
        for event in ('push', 'schedule', 'repository_dispatch', 'workflow_call', ''):
            with self.subTest(event=event), patch.dict(os.environ, {'GITHUB_EVENT_NAME':event}):
                with self.assertRaisesRegex(ValueError, 'manual workflow_dispatch'):
                    plan(publish=True, force=True, mower_channel='dev')

    def test_nightly_selection_uses_the_dev_index_and_rejects_beta_or_draft(self):
        from release_common import nightly_release
        tag = 'v4.1.6-alpha.11.g12345678'
        release = {'tag_name':tag, 'draft':False}
        with patch('release_common.get_json', side_effect=[{'schema':1, 'version':tag}, release]) as request:
            self.assertEqual(nightly_release(), release)
            self.assertEqual(request.call_args.args[0], f'https://api.github.com/repos/ArkMowers/MowerRelease/releases/tags/{tag}')
        with patch('release_common.get_json', return_value={'schema':1, 'version':'v4.1.6-alpha.11'}):
            with self.assertRaisesRegex(ValueError, 'published Nightly'): nightly_release()
        with patch('release_common.get_json', side_effect=[{'schema':1, 'version':tag}, {**release, 'draft':True}]):
            with self.assertRaisesRegex(ValueError, 'unavailable'): nightly_release()

    def test_beta_allocates_after_development_apk(self):
        from release_common import android_version_key, latest_beta
        self.assertGreater(android_version_key('v0.2.18-dev.34'), android_version_key('v0.2.17'))
        beta = {'tag_name':'v0.2.17', 'published_at':'2026-10-09T00:00:00Z'}
        dev = {'tag_name':'v0.2.18-dev.34', 'published_at':'2026-10-10T00:00:00Z'}
        self.assertEqual(latest_beta([beta, dev]), beta)

    def test_development_publish_preserves_latest_and_existing_compatibility_ranges(self):
        import publish_distribution as publisher
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            meta = {'channel':'dev', 'apk':{'version':'0.2.18-dev.34','name':'test.apk'},
                    'maa_python':{'name':'adapter.zip'}, 'source_commit':'a'*40}
            (directory/'android-release.json').write_text(json.dumps(meta))
            for name in ('test.apk', 'adapter.zip', 'distribution.json'):
                (directory/name).write_bytes(b'fixture')
            with patch.object(publisher,'releases',return_value=[]), patch.object(publisher,'notes',return_value='development'), patch.object(publisher,'gh') as gh:
                publisher.publish(directory, 'v0.2.18-dev.34')
            self.assertEqual(gh.call_count, 3)
            self.assertEqual(gh.call_args.args, ('release','edit','v0.2.18-dev.34','--draft=false','--prerelease','--latest=false'))


if __name__ == "__main__": unittest.main()
