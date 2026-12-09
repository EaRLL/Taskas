' bump_version.vbs — увеличивает APP_VERSION_BUILD в version.h на 1.

Option Explicit

Dim path
If WScript.Arguments.Count < 1 Then WScript.Quit 1
path = WScript.Arguments(0)

Dim fso
Set fso = CreateObject("Scripting.FileSystemObject")
If Not fso.FileExists(path) Then WScript.Quit 1

' --- 1. Читаем файл как UTF-8 (ADODB сам отбрасывает BOM, если он был) ---
Dim ts, content
Set ts = CreateObject("ADODB.Stream")
ts.Type = 2             ' adTypeText
ts.Charset = "utf-8"
ts.Open
ts.LoadFromFile path
content = ts.ReadText
ts.Close

' ADODB не всегда отбрасывает BOM при ReadText — снимаем ведущий U+FEFF
' вручную, иначе BOM будет накапливаться (+3 байта) с каждым бампом.
If Len(content) > 0 Then
    If AscW(Left(content, 1)) = &HFEFF Then content = Mid(content, 2)
End If

' --- 2. Инкремент APP_VERSION_BUILD ---
Dim re, matches, oldBuild, newBuild
Set re = New RegExp
re.Pattern = "APP_VERSION_BUILD\s+(\d+)"
re.Global = False
Set matches = re.Execute(content)
If matches.Count = 0 Then WScript.Quit 1
oldBuild = CLng(matches(0).SubMatches(0))
newBuild = oldBuild + 1

re.Pattern = "(APP_VERSION_BUILD\s+)\d+"
content = re.Replace(content, "$1" & newBuild)

' --- 2b. Синхронизируем строку для VERSIONINFO в version_res.h ---
' rc.exe не умеет склеивать L"4" L"." L"694", поэтому в version.h
' держим обычный литерал APP_VERSION_STRING_RAW "4.NNN".
Dim reMajor, mMajor, major
Set reMajor = New RegExp
reMajor.Pattern = "APP_VERSION_MAJOR\s+(\d+)"
Set mMajor = reMajor.Execute(content)
major = "4"
If mMajor.Count > 0 Then major = mMajor(0).SubMatches(0)

re.Pattern = "APP_VERSION_STRING_RAW\s+""[^""]*"""
If re.Test(content) Then
    content = re.Replace(content, "APP_VERSION_STRING_RAW """ & major & "." & newBuild & """")
End If

' --- 3. Пишем UTF-8 (BOM ADODB.Stream с Charset utf-8 добавляет сам) ---
Dim out
Set out = CreateObject("ADODB.Stream")
out.Type = 2
out.Charset = "utf-8"
out.Open
out.WriteText content
out.SaveToFile path, 2  ' adSaveCreateOverWrite
out.Close

WScript.Echo "Version bumped: " & newBuild
