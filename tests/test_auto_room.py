import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import unittest
from unittest.mock import AsyncMock,patch
from desktop.main import LocalService
from desktop.lan import auto_candidates

class AutoRoomTests(unittest.IsolatedAsyncioTestCase):
    def test_virtual_and_link_local_not_auto_selected(self):
        self.assertEqual(auto_candidates([("VPN","10.0.0.2"),("Ethernet","169.254.1.2"),
                         ("Wi-Fi","192.168.1.4"),("Tailscale","100.64.1.2")]),[("Wi-Fi","192.168.1.4")])
    async def test_auto_hosts_and_preserves_preference(self):
        service=object.__new__(LocalService)
        service.preference="auto";service.mode="online"
        async def change(mode,address=None):
            service.mode=mode;service.address=address;service.preference=mode
        service.change_mode=change
        service.info=lambda:{"mode":service.mode,"preference":service.preference}
        with patch("desktop.main.preferred_adapters",return_value=[("Wi-Fi","192.168.1.4")]):
            self.assertEqual(await service.prepare_auto_room(),{"mode":"host","preference":"auto"})
    async def test_failed_bind_falls_back_without_changing_preference(self):
        service=object.__new__(LocalService)
        service.preference="auto";service.mode="online"
        async def change(mode,address=None):
            if mode=="host":raise OSError("port in use")
            service.mode=mode;service.preference=mode
        service.change_mode=change
        service.info=lambda:{"mode":service.mode,"preference":service.preference}
        with patch("desktop.main.preferred_adapters",return_value=[("Wi-Fi","192.168.1.4")]):
            self.assertEqual(await service.prepare_auto_room(),{"mode":"online","preference":"auto"})
    async def test_explicit_auto_room_rechecks_lan_after_manual_online(self):
        service=object.__new__(LocalService);service.preference="online";service.mode="online"
        async def change(mode,address=None):service.mode=mode;service.preference=mode
        service.change_mode=change;service.info=lambda:{"mode":service.mode}
        with patch("desktop.main.preferred_adapters",return_value=[("Wi-Fi","192.168.1.4")]):
            self.assertEqual(await service.prepare_auto_room(),{"mode":"host"})
    async def test_online_is_one_shot(self):
        service=object.__new__(LocalService);service.preference="auto"
        async def change(mode,address=None):service.preference=mode;service.mode=mode
        service.change_mode=change;service.info=lambda:{"mode":service.mode,"preference":service.preference}
        self.assertEqual(await service.prepare_online_room(),{"mode":"online","preference":"auto"})

if __name__=="__main__":unittest.main()
