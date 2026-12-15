import {generateKeyPairSync} from 'node:crypto';
import {mkdirSync,writeFileSync} from 'node:fs';
import {homedir} from 'node:os';
import {join} from 'node:path';
const dir=join(homedir(),'.hft-exchange');
mkdirSync(dir,{recursive:true,mode:0o700});
const {privateKey,publicKey}=generateKeyPairSync('ed25519');
writeFileSync(join(dir,'bridge.pem'),privateKey.export({format:'pem',type:'pkcs8'}),{flag:'wx',mode:0o600});
console.log('HFT_PUBLIC_KEY='+publicKey.export({format:'der',type:'spki'}).toString('base64'));
