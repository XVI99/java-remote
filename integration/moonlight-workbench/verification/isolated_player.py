"""Run a verification-only player on a disposable desktop without input or a focus change."""
import ctypes as c
from ctypes import wintypes as w
import msvcrt
import os
import subprocess
import uuid


class Startup(c.Structure):
    _fields_ = [('cb', w.DWORD), ('reserved', w.LPWSTR), ('desktop', w.LPWSTR), ('title', w.LPWSTR),
                ('geometry', w.DWORD * 7), ('flags', w.DWORD), ('show', w.WORD), ('size', w.WORD),
                ('data', w.LPVOID), ('stdin', w.HANDLE), ('stdout', w.HANDLE), ('stderr', w.HANDLE)]


class Info(c.Structure):
    _fields_ = [('process', w.HANDLE), ('thread', w.HANDLE), ('pid', w.DWORD), ('tid', w.DWORD)]


CREATE_UNICODE_ENVIRONMENT = 0x400
kernel = c.WinDLL('kernel32',use_last_error=True)
user = c.WinDLL('user32',use_last_error=True)
user.CreateDesktopW.restype = w.HANDLE


class PrivatePlayer:
    def __init__(self, executable, cwd, env, output):
        self.returncode = None
        name = 'giantsRemote-Test-' + uuid.uuid4().hex
        desktop = user.CreateDesktopW(name,None,None,0,0x1ff,None)
        if not desktop:
            raise c.WinError(c.get_last_error())
        self.desktop = w.HANDLE(desktop)
        info, si = Info(), Startup()
        si.cb, si.desktop = c.sizeof(si), name
        handle = msvcrt.get_osfhandle(output.fileno())
        si.flags = subprocess.STARTF_USESTDHANDLES
        si.stdout = si.stderr = handle
        block = c.create_unicode_buffer(''.join(k+'='+v+'\0' for k,v in sorted(env.items(),key=lambda x:x[0].upper())))
        try:
            with open(os.devnull,'rb') as null:
                si.stdin = msvcrt.get_osfhandle(null.fileno())
                os.set_handle_inheritable(si.stdin,True)
                os.set_handle_inheritable(handle,True)
                if not kernel.CreateProcessW(str(executable),c.create_unicode_buffer('"'+str(executable)+'"'),
                    None,None,True,CREATE_UNICODE_ENVIRONMENT,block,str(cwd),c.byref(si),c.byref(info)):
                    raise c.WinError(c.get_last_error())
        except BaseException:
            user.CloseDesktop(self.desktop)
            raise
        finally:
            os.set_handle_inheritable(handle,False)
        kernel.CloseHandle(w.HANDLE(info.thread))
        self.process = w.HANDLE(info.process)

    def poll(self):
        if self.returncode is None and kernel.WaitForSingleObject(self.process,0)==0:
            code = w.DWORD()
            if not kernel.GetExitCodeProcess(self.process,c.byref(code)):
                raise c.WinError(c.get_last_error())
            self.returncode = code.value
            kernel.CloseHandle(self.process)
            user.CloseDesktop(self.desktop)
        return self.returncode

    def terminate(self):
        if self.poll() is None:
            kernel.TerminateProcess(self.process,1)

    def wait(self, seconds):
        if self.poll() is None and kernel.WaitForSingleObject(self.process,int(seconds*1000)) != 0:
            raise TimeoutError('Test viewer did not exit')
        return self.poll()
