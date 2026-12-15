#!/usr/bin/env python3
"""从 Rhino jar 内的 org/mozilla/javascript/resources/Messages*.properties 生成同名
ListResourceBundle Java 类源码。

原因：D8 只把 .class 打进 dex，不会打包 jar 里的 .properties 资源文件；Rhino 在语法错误/
运行期错误时调用 ResourceBundle.getBundle("org.mozilla.javascript.resources.Messages", locale)
拼错误消息，资源缺失会抛 MissingResourceException 把真正的错误盖掉。
生成同名类后，ResourceBundle 会用 Rhino 所在 ClassLoader（我们的外置 dex loader）加载它。

用法: gen_rhino_messages.py <rhino.jar> <out_src_dir>
产物: <out_src_dir>/org/mozilla/javascript/resources/Messages.java
      <out_src_dir>/org/mozilla/javascript/resources/Messages_zh_CN.java
"""
import os
import sys
import zipfile

BASE = "org/mozilla/javascript/resources/"
TARGETS = ["Messages", "Messages_zh_CN"]


def java_string(s):
    out = ['"']
    for ch in s:
        o = ord(ch)
        if ch == '\\':
            out.append('\\\\')
        elif ch == '"':
            out.append('\\"')
        elif ch == '\n':
            out.append('\\n')
        elif ch == '\r':
            out.append('\\r')
        elif ch == '\t':
            out.append('\\t')
        elif ch == '\f':
            out.append('\\f')
        elif ch == '\b':
            out.append('\\b')
        elif 0x20 <= o <= 0x7E:
            out.append(ch)
        elif o <= 0xFFFF:
            out.append('\\u%04x' % o)
        else:
            o -= 0x10000
            out.append('\\u%04x\\u%04x' % (0xD800 + (o >> 10), 0xDC00 + (o & 0x3FF)))
    out.append('"')
    return ''.join(out)


def unescape(s):
    """按 java.util.Properties 规则反转义（\\t \\n \\r \\f \\uXXXX \\x -> x）。"""
    out = []
    i = 0
    n = len(s)
    while i < n:
        c = s[i]
        if c != '\\':
            out.append(c)
            i += 1
            continue
        i += 1
        if i >= n:
            break
        c = s[i]
        i += 1
        if c == 't':
            out.append('\t')
        elif c == 'n':
            out.append('\n')
        elif c == 'r':
            out.append('\r')
        elif c == 'f':
            out.append('\f')
        elif c == 'u':
            hx = s[i:i + 4]
            if len(hx) == 4 and all(ch in '0123456789abcdefABCDEF' for ch in hx):
                out.append(chr(int(hx, 16)))
                i += 4
            else:
                out.append('u')
        else:
            out.append(c)
    return ''.join(out)


def parse_properties(raw_bytes):
    """解析 Java .properties（UTF-8 优先，退回 ISO-8859-1；支持续行与转义），返回 dict。"""
    try:
        text = raw_bytes.decode('utf-8')
    except UnicodeDecodeError:
        text = raw_bytes.decode('latin-1')
    raw_lines = text.replace('\r\n', '\n').replace('\r', '\n').split('\n')
    result = {}
    i = 0
    while i < len(raw_lines):
        line = raw_lines[i]
        i += 1
        stripped = line.lstrip(' \t\f')
        if not stripped or stripped[0] in '#!':
            continue
        # 逻辑行：行尾连续奇数个反斜杠表示续行
        buf = line
        while True:
            bs = len(buf) - len(buf.rstrip('\\'))
            if bs % 2 == 1:
                buf = buf[:-1]
                if i >= len(raw_lines):
                    break
                buf += raw_lines[i].lstrip(' \t\f')
                i += 1
            else:
                break
        s = buf.lstrip(' \t\f')
        # 找 key 结束位置（第一个未转义的 = : 空白）
        k = 0
        n = len(s)
        while k < n:
            c = s[k]
            if c == '\\' and k + 1 < n:
                k += 2
                continue
            if c in '=: \t\f':
                break
            k += 1
        key_raw = s[:k]
        while k < n and s[k] in ' \t\f':
            k += 1
        if k < n and s[k] in '=:':
            k += 1
            while k < n and s[k] in ' \t\f':
                k += 1
        value_raw = s[k:]
        key = unescape(key_raw)
        if key:
            result[key] = unescape(value_raw)
    return result


def gen_java(class_name, entries):
    lines = [
        "// 自动生成：来自 Rhino jar 内 " + BASE + class_name + ".properties",
        "// 由 ci/gen_rhino_messages.py 生成，请勿手改。",
        "package org.mozilla.javascript.resources;",
        "",
        "public final class " + class_name + " extends java.util.ListResourceBundle {",
        "    private static final long serialVersionUID = 1L;",
        "",
        "    @Override",
        "    protected Object[][] getContents() {",
        "        return new Object[][] {",
    ]
    for key in sorted(entries):
        lines.append("            {" + java_string(key) + ", " + java_string(entries[key]) + "},")
    lines += [
        "        };",
        "    }",
        "}",
        "",
    ]
    return "\n".join(lines)


def main():
    if len(sys.argv) != 3:
        print("用法: gen_rhino_messages.py <rhino.jar> <out_src_dir>", file=sys.stderr)
        return 2
    jar_path, out_dir = sys.argv[1], sys.argv[2]
    out_pkg = os.path.join(out_dir, "org", "mozilla", "javascript", "resources")
    os.makedirs(out_pkg, exist_ok=True)
    with zipfile.ZipFile(jar_path) as zf:
        names = set(zf.namelist())
        for target in TARGETS:
            entry = BASE + target + ".properties"
            if entry not in names:
                print("FATAL: Rhino jar 缺少 " + entry, file=sys.stderr)
                return 3
            entries = parse_properties(zf.read(entry))
            if not entries:
                print("FATAL: " + entry + " 解析结果为空", file=sys.stderr)
                return 3
            # 基本自检：不允许值里出现未转义的裸控制字符，避免生成非法 Java 源
            for k, v in entries.items():
                if not k or any(ord(c) < 0x20 and c not in '\t\n\r\f' for c in v):
                    print("FATAL: " + entry + " 条目异常: " + repr(k), file=sys.stderr)
                    return 3
            src = gen_java(target, entries)
            path = os.path.join(out_pkg, target + ".java")
            with open(path, "w", encoding="utf-8", newline="\n") as fh:
                fh.write(src)
            print("  %s: %d 条消息 -> %s (%d 字节源码)" % (
                entry, len(entries), path, len(src.encode("utf-8"))))
    return 0


if __name__ == "__main__":
    sys.exit(main())
