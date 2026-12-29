import {expect,it} from 'vitest'
import {sentences,decode} from './learning'
it('shares segmentation and rejects structurally plausible but wrong translations',()=>{
  expect(sentences('Dr. Lee walks. Birds fly.')).toHaveLength(2)
  expect(()=>sentences('不是英文')).toThrow()
  const raw={sentences:[{sentenceId:'s0',components:[{startToken:0,endToken:0,role:'FRAGMENT_HEAD',translation:'Birds'}]}]}
  expect(()=>decode('Birds',raw)).toThrow()
  raw.sentences[0].components[0].translation='鸟类'
  expect(decode('Birds',raw)[0].components).toEqual(raw.sentences[0].components)
})
