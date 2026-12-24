set -eu
umask 077
openssl req -new -x509 -nodes -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -days 2 -subj '/CN=SIROS test issuer CA' -addext 'basicConstraints=critical,CA:TRUE' -addext 'keyUsage=critical,keyCertSign,cRLSign' -keyout ca.key -out ca.pem 2>/dev/null
openssl req -new -nodes -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -subj '/CN=issuer.example' -keyout sd.key -out sd.csr 2>/dev/null
cat >sd.ext <<'EXT'
basicConstraints=critical,CA:false
keyUsage=critical,digitalSignature
subjectAltName=DNS:issuer.example,DNS:issuer.bank.example,URI:https://issuer.example,URI:https://issuer.bank.example
EXT
openssl x509 -req -in sd.csr -CA ca.pem -CAkey ca.key -CAcreateserial -out sd.pem -days 1 -sha256 -extfile sd.ext
