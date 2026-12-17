#!/usr/bin/env python3
"""Fetches the Qualcomm QNN (QAIRT) runtime the NPU image models need.

The libraries are Qualcomm's and are not kept in this repository. This reads
only the needed members out of the public QAIRT zip with HTTP range requests,
and places them where the image module packages them:
  image/src/main/jniLibs/arm64-v8a/  the Android-side runtime and stubs
  image/src/main/assets/qnn/         the Hexagon skeletons, installed to files/dsp
"""
import io
import os
import sys
import time
import urllib.request
import zipfile

VERSION = "2.50.0.260828"
URL = ("https://softwarecenter.qualcomm.com/api/download/software/sdks/"
       f"Qualcomm_AI_Runtime_Community/All/{VERSION}/v{VERSION}.zip")
PREFIX = f"qairt/{VERSION}/lib/"
ANDROID = ["libQnnHtp.so", "libQnnSystem.so", "libQnnHtpPrepare.so"] + [
    f"libQnnHtpV{v}Stub.so" for v in (73, 75, 79, 81)]
SKELS = [f"hexagon-v{v}/unsigned/libQnnHtpV{v}Skel.so" for v in (73, 75, 79, 81)]

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
JNI = os.path.join(ROOT, "image/src/main/jniLibs/arm64-v8a")
ASSETS = os.path.join(ROOT, "image/src/main/assets/qnn")


def fetch(start, end):
    for attempt in range(5):
        try:
            request = urllib.request.Request(URL, headers={"Range": f"bytes={start}-{end}"})
            with urllib.request.urlopen(request, timeout=120) as response:
                return response.read()
        except Exception as error:  # network hiccups: retry with backoff
            if attempt == 4:
                raise
            print(f"retrying range {start}-{end}: {error}", file=sys.stderr)
            time.sleep(5 * (attempt + 1))


class RemoteFile(io.RawIOBase):
    def __init__(self):
        request = urllib.request.Request(URL, headers={"Range": "bytes=0-0"})
        with urllib.request.urlopen(request, timeout=120) as response:
            self.size = int(response.headers["Content-Range"].split("/")[1])
        self.pos = 0

    def seekable(self):
        return True

    def readable(self):
        return True

    def seek(self, offset, whence=0):
        self.pos = offset if whence == 0 else self.pos + offset if whence == 1 else self.size + offset
        return self.pos

    def tell(self):
        return self.pos

    def readinto(self, buffer):
        if self.pos >= self.size:
            return 0
        end = min(self.size, self.pos + len(buffer)) - 1
        data = fetch(self.pos, end)
        buffer[:len(data)] = data
        self.pos += len(data)
        return len(data)


def main():
    os.makedirs(JNI, exist_ok=True)
    os.makedirs(ASSETS, exist_ok=True)
    archive = zipfile.ZipFile(io.BufferedReader(RemoteFile(), buffer_size=8 << 20))
    wanted = {PREFIX + "aarch64-android/" + name: os.path.join(JNI, name) for name in ANDROID}
    wanted.update({PREFIX + skel: os.path.join(ASSETS, os.path.basename(skel)) for skel in SKELS})
    for member, target in wanted.items():
        if os.path.isfile(target) and os.path.getsize(target) == archive.getinfo(member).file_size:
            print(f"have {os.path.basename(target)}")
            continue
        with archive.open(member) as source, open(target + ".part", "wb") as output:
            while True:
                chunk = source.read(8 << 20)
                if not chunk:
                    break
                output.write(chunk)
        os.replace(target + ".part", target)
        print(f"fetched {os.path.basename(target)} ({os.path.getsize(target)} bytes)")


if __name__ == "__main__":
    main()
