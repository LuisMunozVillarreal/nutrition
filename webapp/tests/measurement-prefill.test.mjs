// @vitest-environment jsdom
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { test, vi } from 'vitest'
import React from 'react'
import { fireEvent, render } from '@testing-library/react'
import NewMeasurementPage from '../src/app/measurements/new/page.tsx'

vi.mock('next/navigation', () => ({ useRouter: () => ({}) }))

test('new measurements open on the decimal weight input before optional body fat', () => {
  const view = render(React.createElement(NewMeasurementPage))
  const weight = view.getByRole('spinbutton', { name: /Weight/ })
  assert.ok(document.activeElement === weight)
  assert.ok(view.getAllByRole('spinbutton')[0] === weight)
  assert.equal(weight.inputMode, 'decimal')
  fireEvent.change(weight, { target: { value: '81.5' } })
  assert.equal(weight.valueAsNumber, 81.5)
  assert.ok(weight.checkValidity())
  view.unmount()
})

test('new measurement page leaves optional body fat blank', async () => {
  const source = await readFile(
    `${import.meta.dirname}/../src/app/measurements/new/page.tsx`,
    'utf8',
  )

  assert.match(source, /bodyFatPerc: optionalNumberVariable\(form\.bodyFatPerc\)/)
  assert.doesNotMatch(source, /PREVIOUS_BODY_FAT_QUERY/)
  assert.doesNotMatch(source, /latestMeasurement/)
  assert.doesNotMatch(source, /loadAndPrefillPreviousBodyFat/)
  const bodyFatField = source.slice(
    source.indexOf('label="Body Fat (%)"'),
    source.indexOf('/>', source.indexOf('label="Body Fat (%)"')),
  )
  assert.doesNotMatch(bodyFatField, /required/)
})
