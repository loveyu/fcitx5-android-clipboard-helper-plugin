#!/bin/bash

# 生成 Android 签名密钥和 GitHub Secrets 所需信息的脚本

set -euo pipefail

KEYSTORE_FILE="release.keystore"
PROPERTIES_FILE="keystore.properties"

echo "=== Android Release Keystore 生成工具 ==="
echo ""

# 检查 keytool 是否可用
if ! command -v keytool &> /dev/null; then
    echo "错误: 未找到 keytool，请确保已安装 JDK"
    exit 1
fi

# 交互式输入
read -rp "请输入密钥别名 (默认: fachp): " KEY_ALIAS
KEY_ALIAS=${KEY_ALIAS:-fachp}

read -rsp "请输入密钥库密码: " STORE_PASSWORD
echo ""
read -rsp "请确认密钥库密码: " STORE_PASSWORD_CONFIRM
echo ""

if [ "${#STORE_PASSWORD}" -lt 6 ]; then
    echo "错误: 密码长度至少 6 位"
    exit 1
fi

if [ "$STORE_PASSWORD" != "$STORE_PASSWORD_CONFIRM" ]; then
    echo "错误: 两次密码不一致"
    exit 1
fi

# PKCS12 密钥库要求密钥密码与密钥库密码一致，避免 keytool 忽略独立 keypass 导致配置失效
KEY_PASSWORD="$STORE_PASSWORD"

escape_prop_value() {
    local v="$1"
    v="${v//\\/\\\\}"
    v="${v//=/\\=}"
    v="${v//:/\\:}"
    v="${v//#/\\#}"
    v="${v//!/\\!}"
    if [[ "$v" == " "* ]]; then
        v="\\$v"
    fi
    printf '%s' "$v"
}

read -rp "请输入有效期 (天，默认: 10000): " VALIDITY
VALIDITY=${VALIDITY:-10000}

echo ""
echo "=== 填写证书信息 ==="
read -rp "您的姓名或组织 (CN，默认: fachp): " CN
CN=${CN:-fachp}
read -rp "组织单位 (OU，默认: fachp): " OU
OU=${OU:-fachp}
read -rp "组织 (O，默认: fachp): " O
O=${O:-fachp}
read -rp "城市 (L，默认: Beijing): " L
L=${L:-Beijing}
read -rp "省份 (ST，默认: Beijing): " ST
ST=${ST:-Beijing}
read -rp "国家代码 (C，默认: CN): " C
C=${C:-CN}

# 通过环境变量传密，避免口令出现在进程参数列表中
echo ""
echo "正在生成密钥库..."
umask 077
KT_STORE_PASS="$STORE_PASSWORD" KT_KEY_PASS="$KEY_PASSWORD" keytool -genkeypair \
    -v \
    -storetype PKCS12 \
    -keystore "$KEYSTORE_FILE" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity "$VALIDITY" \
    -storepass:env KT_STORE_PASS \
    -keypass:env KT_KEY_PASS \
    -dname "CN=$CN, OU=$OU, O=$O, L=$L, ST=$ST, C=$C"

# 生成 keystore.properties（转义特殊字符，避免 Properties.load 破坏密码）
{
    printf 'STORE_FILE=%s\n' "$(escape_prop_value "$KEYSTORE_FILE")"
    printf 'STORE_PASSWORD=%s\n' "$(escape_prop_value "$STORE_PASSWORD")"
    printf 'KEY_ALIAS=%s\n' "$(escape_prop_value "$KEY_ALIAS")"
    printf 'KEY_PASSWORD=%s\n' "$(escape_prop_value "$KEY_PASSWORD")"
} > "$PROPERTIES_FILE"
chmod 600 "$KEYSTORE_FILE" "$PROPERTIES_FILE"

echo ""
echo "=== 生成完成 ==="
echo ""
echo "已生成受保护文件 (权限 600):"
echo "  - $KEYSTORE_FILE"
echo "  - $PROPERTIES_FILE"
echo ""
echo "GitHub Secrets 配置提示:"
echo "  - KEYSTORE_BASE64: 执行 'base64 -w 0 $KEYSTORE_FILE' 获取"
echo "  - KEY_ALIAS: $KEY_ALIAS"
echo "  - KEYSTORE_PASSWORD / KEY_PASSWORD: 请使用刚才输入的密码（未在终端明文回显）"
echo ""
echo "注意: keystore.properties 和 release.keystore 已在 .gitignore 中排除，不会被提交到仓库。"
