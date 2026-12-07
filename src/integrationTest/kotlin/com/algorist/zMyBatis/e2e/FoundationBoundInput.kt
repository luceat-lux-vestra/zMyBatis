package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.elements.button
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.textField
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

/** Use the actual Swing widgets, never the product's internal test helpers. */
internal fun Driver.submitBoundInput(input: BoundInput) {
    ui.dialog(title = "Enter MyBatis Parameters") {
        when (input) {
            is BoundInput.Scalar -> {
                val field = textField()
                check(field.text.isEmpty())
                field.click()
                field.keyboard { typeText(input.value) }
            }
            is BoundInput.ListJson -> {
                val field = textArea()
                check(field.text.isEmpty())
                field.text = input.value
            }
            is BoundInput.Fields -> {
                waitFor("all source-proven nested fields", timeout = 20.seconds) {
                    xx(JTextAreaUi::class.java) { byType("com.intellij.ui.components.JBTextField") }
                        .list().count { it.component.isShowing() } == input.values.size
                }
                val fields = xx(JTextAreaUi::class.java) { byType("com.intellij.ui.components.JBTextField") }
                    .list().filter { it.component.isShowing() }
                val named = fields.associateBy { field ->
                    cast(field.component, FoundationAccessibleComponent::class).getAccessibleContext().getAccessibleName()
                }
                check(named.keys == input.values.keys && fields.size == named.size)
                val tabs = cast(x("//div[@class='JTabbedPane']", UiComponent::class.java).component, FoundationInputTabs::class)
                check(tabs.getTabCount() == 2 && tabs.getTitleAt(0) == "Fields" && tabs.getTitleAt(1) == "JSON")
                check(tabs.getSelectedIndex() == 0)
                input.values.forEach { (path, value) ->
                    val field = named.getValue(path)
                    check(field.text.isEmpty())
                    field.text = value
                }
            }
            is BoundInput.ObjectJson -> {
                val tabs = cast(x("//div[@class='JTabbedPane']", UiComponent::class.java).component, FoundationInputTabs::class)
                check(tabs.getTabCount() == 2 && tabs.getTitleAt(0) == "Fields" && tabs.getTitleAt(1) == "JSON")
                check(tabs.getSelectedIndex() == 0)
                withContext(OnDispatcher.EDT) { tabs.setSelectedIndex(1) }
                check(tabs.getSelectedIndex() == 1)
                val field = textArea()
                val template = field.text.replace(Regex("\\s+"), "")
                check(template.contains("\"user\":{\"id\":1}") &&
                    template.contains("\"cust\":{\"name\":\"test\"}") &&
                    template.contains("\"test\":null")) { "Missing source-proven nested JSON template" }
                field.text = input.value
            }
        }
        button("OK").click()
    }
}
