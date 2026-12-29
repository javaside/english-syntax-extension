import {segmentBlock,tokenize} from '../../chrome-plugin/src/language/segmenter'
import {validateCoreBatch} from '../../chrome-plugin/src/language/analysis-validator'
import {CORE_PROMPT_VERSION} from '../../chrome-plugin/src/shared/versions'
export {CORE_PROMPT_VERSION}

export function sentences(input:string) {
  if(input.length>800 || /[\x00-\x08\x0b\x0c\x0e-\x1f]/.test(input)) throw Error()
  const parts=segmentBlock(input)
  if(!parts.length || parts.length>6) throw Error()
  return parts.map(({text},i)=>{
    const english=text.match(/[a-z]/gi)?.length??0
    if(!english || english < (text.match(/\p{L}/gu)?.length??0)*0.6) throw Error()
    return {sentenceId:`s${i}`,text,tokens:tokenize(text)}
  })
}
export function decode(input:string,raw:unknown) {
  const result=validateCoreBatch(raw,sentences(input),'official')
  if(!result.ok) throw Error()
  return result.value
}
