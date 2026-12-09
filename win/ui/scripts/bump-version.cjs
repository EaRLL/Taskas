// ui/scripts/bump-version.cjs
const fs=require('fs');
const path=require('path');

const pkgPath=path.resolve(__dirname,'..','package.json');
const pkg=JSON.parse(fs.readFileSync(pkgPath,'utf8'));

const parts=pkg.version.split('.');
if(parts.length===2) {
    parts[1]=(parseInt(parts[1],10)+1).toString();
} else {
    parts[parts.length-1]=(parseInt(parts[parts.length-1],10)+1).toString();
}
pkg.version=parts.join('.');

fs.writeFileSync(pkgPath,JSON.stringify(pkg,null,2)+'\n','utf8');
console.log(`Version bumped: ${pkg.version}`);