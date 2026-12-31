#!/bin/bash
# Builds "OmniLink ZL60 Setup.exe" and the tests with the compiler in the .NET SDK. Needs no downloads.
# Usage: build.sh <omnilink.apk> <out folder> [platform-tools folder]
set -e
cd "$(dirname "$0")"
APK=$1; OUT=$2; PT=${3:-C:/platform-tools}
FW=C:/Windows/Microsoft.NET/Framework64/v4.0.30319
CSC="$(ls -d "C:/Program Files/dotnet/sdk/"*/Roslyn/bincore/csc.dll | tail -1)"
mkdir -p "$OUT"
python gen_xaml.py
R="-nologo -nostdlib -noconfig -langversion:latest -nowarn:1701,1702 -optimize+ -r:$FW/mscorlib.dll -r:$FW/System.dll -r:$FW/System.Core.dll -r:$FW/System.Xml.dll -r:$FW/System.Xml.Linq.dll -r:$FW/System.Xaml.dll -r:$FW/System.Management.dll -r:$FW/System.Web.Extensions.dll -r:$FW/WPF/WindowsBase.dll -r:$FW/WPF/PresentationCore.dll -r:$FW/WPF/PresentationFramework.dll"
CODE="app/Radio.cs app/Model.cs app/ViewModel.cs app/Program.cs -res:app/MainWindow.xaml,MainWindow.xaml"
dotnet "$CSC" $R -target:winexe -main:OmniLinkZl60.Program -out:"$OUT/OmniLink ZL60 Setup.exe" $CODE \
  -res:"$APK",omnilink.apk -res:"$PT/adb.exe",adb.exe -res:"$PT/AdbWinApi.dll",AdbWinApi.dll -res:"$PT/AdbWinUsbApi.dll",AdbWinUsbApi.dll -res:"$PT/NOTICE.txt",NOTICE.txt
if [ -f tests/Tests.cs ]; then
  dotnet "$CSC" $R -target:exe -main:Tests -out:"$OUT/tests.exe" $CODE tests/Tests.cs
  dotnet "$CSC" $R -target:exe -out:"$OUT/fakeadb.exe" tests/FakeAdb.cs
fi
ls -la "$OUT"
