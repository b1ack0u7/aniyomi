package tachiyomi.domain.category

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.model.Category
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class CategoryReferenceSerializationTest {
    @Test
    fun `old serialized category arguments remain readable without a lifetime permission`() {
        val input = requireNotNull(javaClass.getResourceAsStream("/category-reference/legacy-category.ser"))
        val category = ObjectInputStream(input).use { it.readObject() as Category }
        category shouldBe Category(7, "Legacy category", 3, 17, true)
        category.referenceIdentity shouldBe null
    }

    @Test
    fun `serialized category arguments never preserve a lifetime permission`() {
        val original = Category(7, "Current category", 3, 17, true, "transient-permission")
        val bytes = ByteArrayOutputStream().also { buffer ->
            ObjectOutputStream(buffer).use { it.writeObject(original) }
        }.toByteArray()
        bytes.toString(Charsets.ISO_8859_1).contains("transient-permission") shouldBe false
        val reopened = ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() as Category }
        reopened shouldBe original.copy(referenceIdentity = null)
    }
}
