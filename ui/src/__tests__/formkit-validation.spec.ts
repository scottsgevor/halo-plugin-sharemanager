import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

// 复刻 @formkit/validation parseRule 的参数切分逻辑
function splitArgs(rule: string): string[] {
  const match = rule.trim().match(/^([*+?()0-9]*[a-zA-Z][a-zA-Z0-9_]+)(?::(.*)+)?$/i)
  const raw = match?.[2]
  return raw ? raw.split(',').map((s) => s.trim()) : []
}

// 复刻 @formkit/rules matches 的正则识别条件
function isRegexArg(arg: string): boolean {
  return arg.startsWith('/') && arg.endsWith('/')
}

// 仅复刻 length / matches 的最小语义（skipEmpty 由 FormKit 处理，与此无关）
function evaluate(validation: string, value: string): boolean {
  return validation.split('|').every((part) => {
    const trimmed = part.trim()
    const colon = trimmed.indexOf(':')
    const name = colon >= 0 ? trimmed.slice(0, colon) : trimmed
    const raw = colon >= 0 ? trimmed.slice(colon + 1) : ''
    if (name === 'length') {
      const [min, max] = raw.split(',').map(Number)
      return value.length >= min && value.length <= max
    }
    if (name === 'matches') {
      const args = splitArgs(trimmed)
      if (args.length !== 1) {
        return false
      }
      const regex = isRegexArg(args[0]) ? new RegExp(args[0].slice(1, -1)) : null
      return regex ? regex.test(value) : args[0] === value
    }
    return true
  })
}

describe('FormKit validation strings', () => {
  const sources = [
    fileURLToPath(new URL('../components/ShareLinkFormModal.vue', import.meta.url)),
  ]

  for (const path of sources) {
    it(`${path} 的 matches 参数是完整正则`, () => {
      const content = readFileSync(path, 'utf8')
      const rules = [...content.matchAll(/validation="([^"]+)"/g)].map((m) => m[1])
      for (const rule of rules) {
        expect(rule.trim().startsWith('+'), '不要用 + 前缀禁用 skipEmpty').toBe(false)
        for (const part of rule.split('|')) {
          if (!part.trim().startsWith('matches:')) continue
          const args = splitArgs(part)
          expect(args.length, `${part} 的 matches 参数被逗号切碎`).toBe(1)
          expect(isRegexArg(args[0]), `${part} 的正则参数首尾缺 /`).toBe(true)
        }
      }
    })
  }
})

describe('slug 校验语义（与服务端 ^[a-zA-Z0-9_-]{2,64}$ 一致）', () => {
  const slug = 'length:2,64|matches:/^[a-zA-Z0-9_-]+$/'

  it('接受合法的编辑态 slug', () => {
    expect(evaluate(slug, 'rpy9bgzt')).toBe(true)
    expect(evaluate(slug, 'ab')).toBe(true)
  })

  it('拒绝过短与非法字符', () => {
    expect(evaluate(slug, 'a')).toBe(false)
    expect(evaluate(slug, 'abc!')).toBe(false)
  })
})

describe('提取码校验语义（与服务端 ^[a-zA-Z0-9]{4,8}$ 一致）', () => {
  const password = 'length:4,8|matches:/^[a-zA-Z0-9]+$/'

  it('接受 4-8 位字母数字', () => {
    expect(evaluate(password, 'Ab3k')).toBe(true)
    expect(evaluate(password, 'Ab3k9x')).toBe(true)
  })

  it('拒绝过短与非法字符', () => {
    expect(evaluate(password, 'abc')).toBe(false)
    expect(evaluate(password, 'abc!')).toBe(false)
  })
})
