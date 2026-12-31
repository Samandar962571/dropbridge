"""Local file queue / opaque range API tests; actual Win32 IPC in packaged self-test."""
import asyncio
import io
import zipfile
import os
import re
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path
import sys
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from aiohttp import ClientSession
from desktop.external_share import PendingShares, MAX_RANGE, valid_local_path, entry_lstat, file_signature, safe_rejection_reason, local_dos_path
from desktop.clipboard import Clipboard
from desktop.proxy import create_app, bind


class NoClipboard:
    def copy(self, _): pass
    def paste(self): return ''


class PendingShareTests(unittest.TestCase):
    def test_windows_local_path_normalization_rejects_unc_and_device_paths(self):
        self.assertEqual(local_dos_path(r'\\?\C:\Users\Name\File.txt'),
                         local_dos_path(r'c:\users\name\file.txt'))
        for value in (r'\\?\UNC\server\share\file', r'\\server\share\file',
                      r'\\.\PhysicalDrive0', r'C:relative'):
            with self.assertRaises(ValueError):
                local_dos_path(value)

    def test_diagnostics_never_expose_paths(self):
        self.assertEqual(safe_rejection_reason(ValueError('File redirected')), 'File redirected')
        self.assertNotIn('private', safe_rejection_reason(ValueError('private path')))
        self.assertNotIn('private', safe_rejection_reason(OSError(13, 'private path')))
        with tempfile.TemporaryDirectory() as d:
            folder = Path(d) / 'private'
            folder.mkdir()
            shares = PendingShares(diagnostics=True)
            try:
                with patch('desktop.external_share.archive_folder', side_effect=ValueError('File redirected')):
                    self.assertEqual(shares.enqueue([str(folder)]), {'accepted': 0, 'rejected': 1})
                self.assertEqual(shares.last_rejection, 'File redirected')
            finally:
                shares.close()

    def test_windows_entry_uses_uncached_identity_without_following_links(self):
        # Windows DirEntry.stat() omits file IDs; simulate that behavior on
        # every platform so archive traversal cannot regress unnoticed.
        class CachedEntry:
            def stat(self, **kwargs):
                raise AssertionError("Windows must not use cached DirEntry.stat")
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / 'nested'
            path.mkdir()
            self.assertEqual(file_signature(entry_lstat(CachedEntry(), path, windows=True)),
                             file_signature(path.lstat()))
            with os.scandir(d) as entries:
                entry = next(entries)
                self.assertEqual(file_signature(entry_lstat(entry, path, windows=False)),
                                 file_signature(path.lstat()))

    def test_no_path_exposure_and_exact_ranges(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d)/'private example ü.txt'
            p.write_bytes(b'0123456789')
            shares = PendingShares()
            try:
                self.assertEqual(shares.enqueue([str(p)]), {'accepted': 1, 'rejected': 0})
                listing = shares.list()
                item = listing['files'][0]
                self.assertEqual(set(item), {'id','name','size'})
                self.assertEqual(item['name'],p.name)
                self.assertEqual(item['size'],10)
                self.assertNotIn(str(p),str(listing))
                self.assertEqual(shares.read_range(item['id'],3,5),(b'345',10))
                self.assertEqual(shares.read_range(item['id'],3,5),(b'345',10))
                with self.assertRaises(ValueError): shares.read_range(item['id'],0,10)
                self.assertTrue(shares.discard(item['id']))
                with self.assertRaises(KeyError): shares.read_range(item['id'],0,0)
            finally:shares.close()

    def test_limits_invalid_files_duplicate_and_expiry(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d)
            a,b,c=[root/x for x in ('a','b','c')]
            a.write_bytes(b'12345');b.write_bytes(b'6789');c.write_bytes(b'X'*11)
            now=[10]
            shares=PendingShares(max_files=2,max_file=10,max_total=8,ttl=10,clock=lambda:now[0])
            try:
                self.assertFalse(valid_local_path('normal-relative.txt'))
                self.assertFalse(valid_local_path('a\x00b'))
                self.assertEqual(shares.enqueue([str(a),str(b),str(root),str(c),str(a),'missing']),
                    {'accepted':1,'rejected':5})
                entry=shares.list()['files'][0]
                now[0]=19
                self.assertEqual(shares.read_range(entry['id'],0,4),(b'12345',5))
                now[0]=20
                self.assertEqual(len(shares.list()['files']),1)
                now[0]=30
                self.assertEqual(shares.list()['files'],[])
                self.assertEqual(shares.enqueue([str(b)]),{'accepted':1,'rejected':0})
                with self.assertRaises(KeyError):shares.read_range('invalid',0,0)
                shares.clear_rejected()
                self.assertEqual(shares.list()['rejected'],0)
            finally:shares.close()

    def test_folder_snapshot_exact_relative_entries_and_empty_directory(self):
        with tempfile.TemporaryDirectory() as d:
            folder=Path(d)/'family photos'
            folder.mkdir();(folder/'sub').mkdir();(folder/'empty').mkdir()
            (folder/'first.txt').write_bytes(b'original')
            (folder/'sub'/'photo.jpg').write_bytes(bytes(range(256))*1000)
            shares=PendingShares()
            try:
                self.assertEqual(shares.enqueue([str(folder)]),{'accepted':1,'rejected':0})
                entry=shares.list()['files'][0]
                self.assertEqual(entry['name'],'family photos.zip')
                self.assertNotIn(str(folder),str(entry))
                self.assertEqual(shares.enqueue([str(folder)]),{'accepted':0,'rejected':1})
                # It is a local snapshot, not a later read from the directory.
                (folder/'first.txt').write_bytes(b'edited')
                data=b''.join(shares.read_range(entry['id'],i,min(i+MAX_RANGE,entry['size'])-1)[0]
                             for i in range(0,entry['size'],MAX_RANGE))
                with zipfile.ZipFile(io.BytesIO(data)) as z:
                    self.assertIsNone(z.testzip())
                    self.assertEqual(set(z.namelist()),{'family photos/','family photos/sub/','family photos/empty/',
                        'family photos/first.txt','family photos/sub/photo.jpg'})
                    self.assertEqual(z.read('family photos/first.txt'),b'original')
                    self.assertEqual(z.read('family photos/sub/photo.jpg'),bytes(range(256))*1000)
                self.assertTrue(shares.discard(entry['id']))
                self.assertFalse(shares.list()['files'])
            finally:shares.close()

    @unittest.skipUnless(os.name!='nt','Windows link creation may require development mode')
    def test_folder_links_and_special_names_never_yield_partial_archive(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);folder=root/'selected';folder.mkdir();(folder/'good.txt').write_bytes(b'safe')
            outside=root/'outside';outside.mkdir();(outside/'private.txt').write_bytes(b'not selected')
            (folder/'junction').symlink_to(outside,target_is_directory=True)
            shares=PendingShares()
            try:
                self.assertEqual(shares.enqueue([str(folder)]),{'accepted':0,'rejected':1})
                self.assertFalse(shares.list()['files'])
                (folder/'junction').unlink();(folder/'..\\unsafe').write_bytes(b'no zip-slip')
                self.assertEqual(shares.enqueue([str(folder)]),{'accepted':0,'rejected':1})
                self.assertFalse(shares.list()['files'])
                alias=root/'alias';alias.symlink_to(root,target_is_directory=True)
                (folder/'..\\unsafe').unlink()
                self.assertEqual(shares.enqueue([str(alias/'selected')]),{'accepted':0,'rejected':1})
                self.assertFalse(shares.list()['files'])
            finally:shares.close()

    def test_folder_archive_limits_include_overhead_and_total(self):
        with tempfile.TemporaryDirectory() as d:
            folder=Path(d)/'selected';folder.mkdir();(folder/'a.txt').write_bytes(b'12345')
            shares=PendingShares(max_file=128,max_total=128)
            try:
                self.assertEqual(shares.enqueue([str(folder)]),{'accepted':0,'rejected':1})
                self.assertFalse(shares.list()['files'])
            finally:shares.close()

    @unittest.skipUnless(os.name!='nt','Windows link creation may require development mode')
    def test_symlink_rejected_and_modification_invalidates(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);path=root/'original';path.write_bytes(b'initial')
            link=root/'symlink';link.symlink_to(path)
            shares=PendingShares()
            try:
                self.assertEqual(shares.enqueue([str(link)]),{'accepted':0,'rejected':1})
                self.assertEqual(shares.enqueue([str(path)]),{'accepted':1,'rejected':0})
                identifier=shares.list()['files'][0]['id']
                path.write_bytes(b'changed bytes')
                with self.assertRaises(OSError):shares.read_range(identifier,0,1)
                self.assertEqual(shares.list()['files'],[])
            finally:shares.close()


class ProxyExternalShareTests(unittest.IsolatedAsyncioTestCase):
    async def test_requires_loopback_token_and_only_opaque_ranges(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d)/'selected.dat';contents=bytes(range(256))*600;p.write_bytes(contents)
            shares=PendingShares();shares.enqueue([str(p)])
            runner,url=await bind(create_app(Clipboard(NoClipboard()),external_shares=shares))
            try:
                async with ClientSession() as client:
                    async with client.get(url) as response:
                        token=re.search('name="dropbridge-native-token" content="([^"]+)"',await response.text()).group(1)
                    prefix=url+'/native/external-share';headers={'X-DropBridge-Native':token}
                    async with client.get(prefix) as r:self.assertEqual(r.status,403)
                    async with client.get(prefix,headers={**headers,'Origin':'https://remote.test'}) as r:self.assertEqual(r.status,403)
                    async with client.get(prefix,headers={**headers,'Host':'evil.test'}) as r:self.assertEqual(r.status,403)
                    async with client.get(prefix,headers=headers) as r:
                        info=await r.json();self.assertEqual(r.status,200);self.assertNotIn(str(p),str(info))
                    identifier=info['files'][0]['id'];source=prefix+'/file/'+identifier
                    async with client.get(source,headers={'Range':'bytes=0-3'}) as r:self.assertEqual(r.status,403)
                    async with client.get(source,headers=headers) as r:self.assertEqual(r.status,416)
                    async with client.get(source,headers={**headers,'Range':f'bytes=0-{MAX_RANGE}'}) as r:self.assertEqual(r.status,416)
                    async with client.get(source,headers={**headers,'Range':'bytes=10-100'}) as r:
                        self.assertEqual(r.status,206);self.assertEqual(await r.read(),contents[10:101])
                        self.assertEqual(r.headers['Content-Range'],f'bytes 10-100/{len(contents)}')
                        self.assertEqual(r.headers['Cache-Control'],'no-store')
                    async with client.get(source,headers={**headers,'Range':'bytes=10-100'}) as r:self.assertEqual(await r.read(),contents[10:101])
                    async with client.get(prefix+'/file/nonexistent',headers={**headers,'Range':'bytes=0-0'}) as r:self.assertEqual(r.status,404)
                    async with client.post(prefix+'/discard',json={'id':identifier}) as r:self.assertEqual(r.status,403)
                    async with client.post(prefix+'/discard',headers=headers,json={'path':str(p)}) as r:self.assertEqual(r.status,400)
                    async with client.post(prefix+'/discard',headers=headers,json={'id':identifier}) as r:self.assertTrue((await r.json())['discarded'])
                    async with client.get(source,headers={**headers,'Range':'bytes=10-100'}) as r:self.assertEqual(r.status,404)
            finally:
                await runner.cleanup();shares.close()


if __name__=='__main__':unittest.main()
