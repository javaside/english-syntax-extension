import {sentences,decode,CORE_PROMPT_VERSION} from './src/learning.ts'
import {readFileSync} from 'node:fs'
try {
  const {text,result}=JSON.parse(readFileSync(0,'utf8'))
  const job={contract:1,templateVersion:CORE_PROMPT_VERSION,payload:{sentences:sentences(text)}}
  const validated=result===undefined ? undefined : {sentences:decode(text,result).map(({sentenceId,components})=>({sentenceId,components}))}
  process.stdout.write(JSON.stringify({job,validated}))
} catch { process.exitCode=1 }
