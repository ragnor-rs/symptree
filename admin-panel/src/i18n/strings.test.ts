import { describe, expect, it } from 'vitest'
import { STRINGS } from './strings'

// Mirrors the backend MessageCatalogConsistencyTest (AC-XKH348.7): the ru and en
// bundles must define exactly the same key set, and no value may be blank.
describe('i18n catalog parity', () => {
  const ruKeys = Object.keys(STRINGS.ru).sort()
  const enKeys = Object.keys(STRINGS.en).sort()

  it('ru and en define the identical key set', () => {
    expect(enKeys).toEqual(ruKeys)
  })

  it('every key in ru exists in en and vice versa', () => {
    for (const key of ruKeys) expect(STRINGS.en).toHaveProperty(key)
    for (const key of enKeys) expect(STRINGS.ru).toHaveProperty(key)
  })

  it('no translation is blank', () => {
    for (const [key, value] of Object.entries(STRINGS.ru)) {
      expect(value.trim(), `ru.${key}`).not.toBe('')
    }
    for (const [key, value] of Object.entries(STRINGS.en)) {
      expect(value.trim(), `en.${key}`).not.toBe('')
    }
  })
})
