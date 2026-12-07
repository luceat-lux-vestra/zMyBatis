package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.ui.Finder
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.elements.JTextComponentUI
import com.intellij.driver.sdk.ui.components.elements.button
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import kotlin.time.Duration.Companion.seconds

@Remote("javax.swing.JComponent")
interface FoundationAccessibleComponent {
    fun getAccessibleContext(): FoundationAccessibleContext
}

@Remote("javax.accessibility.AccessibleContext")
interface FoundationAccessibleContext {
    fun getAccessibleName(): String?
}

@Remote("javax.swing.JTabbedPane")
interface FoundationInputTabs {
    fun getTabCount(): Int
    fun getTitleAt(index: Int): String
    fun getSelectedIndex(): Int
    fun setSelectedIndex(index: Int)
}

// ContractParameterInputDialog populates fields asynchronously on the EDT.
// Locate exactly the showing widgets of the expected kind, not a hidden tab
// or the first arbitrary text component in the dialog.
private fun Finder.boundInputEditors(type: String, count: Int): List<JTextComponentUI> {
    fun visible() = xx(JTextComponentUI::class.java) { byType(type) }
        .list().filter { it.component.isShowing() }
    waitFor("visible input editors ($type, count=$count)", timeout = 20.seconds) { visible().size == count }
    return visible().also { check(it.size == count) }
}

private fun JTextComponentUI.enterExactValue(value: String) {
    check(text.isEmpty()) { "Expected a fresh empty parameter field" }
    text = value // SDK JTextComponentUI setter dispatches to EDT.
    check(text == value) { "Parameter field did not retain the entered value" }
}

/** Use the actual Swing widgets, never the product's internal test helpers. */
internal fun Driver.submitBoundInput(input: BoundInput) {
    ui.dialog(title = "Enter MyBatis Parameters") {
        when (input) {
            is BoundInput.Scalar -> {
                boundInputEditors("com.intellij.ui.components.JBTextField", 1).single().enterExactValue(input.value)
            }
            is BoundInput.ListJson -> {
                boundInputEditors("com.intellij.ui.components.JBTextArea", 1).single().enterExactValue(input.value)
            }
            is BoundInput.Fields -> {
                val fields = boundInputEditors("com.intellij.ui.components.JBTextField", input.values.size)
                val named = fields.associateBy { field ->
                    cast(field.component, FoundationAccessibleComponent::class).getAccessibleContext().getAccessibleName()
                }
                check(named.keys == input.values.keys && fields.size == named.size)
                val tabs = cast(x("//div[@class='JTabbedPane']", UiComponent::class.java).component, FoundationInputTabs::class)
                check(tabs.getTabCount() == 2 && tabs.getTitleAt(0) == "Fields" && tabs.getTitleAt(1) == "JSON")
                check(tabs.getSelectedIndex() == 0)
                input.values.forEach { (path, value) ->
                    val field = named.getValue(path)
                    field.enterExactValue(value)
                }
            }
            is BoundInput.ObjectJson -> {
                val tabs = cast(x("//div[@class='JTabbedPane']", UiComponent::class.java).component, FoundationInputTabs::class)
                check(tabs.getTabCount() == 2 && tabs.getTitleAt(0) == "Fields" && tabs.getTitleAt(1) == "JSON")
                check(tabs.getSelectedIndex() == 0)
                withContext(OnDispatcher.EDT) { tabs.setSelectedIndex(1) }
                check(tabs.getSelectedIndex() == 1)
                val field = boundInputEditors("com.intellij.ui.components.JBTextArea", 1).single()
                val template = field.text.replace(Regex("\\s+"), "")
                check(template.contains("\"user\":{\"id\":1}") &&
                    template.contains("\"cust\":{\"name\":\"test\"}") &&
                    template.contains("\"test\":null")) { "Missing source-proven nested JSON template" }
                field.text = input.value
                check(field.text == input.value) { "JSON editor did not retain the entered object" }
            }
        }
        val ok = button("OK")
        waitFor("enabled parameter submission", timeout = 20.seconds) {
            ok.component.isShowing() && ok.isEnabled()
        }
        // Target the actual enabled button once. The caller requires the
        // preview (or diagnoses refusal); no duplicate submit or action retry.
        ok.postClick()
    }
}
