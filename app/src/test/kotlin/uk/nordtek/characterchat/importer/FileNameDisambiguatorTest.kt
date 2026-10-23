package uk.nordtek.characterchat.importer

import org.junit.Assert.assertEquals
import org.junit.Test

class FileNameDisambiguatorTest {
    @Test fun returnsDesiredWhenFree() {
        assertEquals("motion.vmd", FileNameDisambiguator.uniqueName("motion.vmd", emptySet()))
    }
    @Test fun suffixesBeforeExtensionOnCollision() {
        assertEquals("motion-1.vmd", FileNameDisambiguator.uniqueName("motion.vmd", setOf("motion.vmd")))
    }
    @Test fun incrementsUntilFree() {
        assertEquals("motion-2.vmd",
            FileNameDisambiguator.uniqueName("motion.vmd", setOf("motion.vmd", "motion-1.vmd")))
    }
    @Test fun handlesNoExtension() {
        assertEquals("dance-1", FileNameDisambiguator.uniqueName("dance", setOf("dance")))
    }
    @Test fun handlesLeadingDotName() {
        assertEquals(".vmd-1", FileNameDisambiguator.uniqueName(".vmd", setOf(".vmd")))
    }
}
