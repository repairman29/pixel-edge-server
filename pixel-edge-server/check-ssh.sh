#!/data/data/com.termux/files/usr/bin/sh
echo "HOME=$HOME"
echo "USER=$(whoami)"
ls -la ~/.ssh/
cat ~/.ssh/authorized_keys
