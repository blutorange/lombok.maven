package org.projectlombok.test_test;

import org.junit.jupiter.api.Test;
import org.projectlombok.test.DataExample;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for simple App.
 */
class AppTest
{
    /**
     * Rigourous Test :-)
     */
    @Test
    public void testApp() {
        final DataExample dex1 = new DataExample("One");
        dex1.setScore(1);
        final DataExample dex2 = new DataExample("Two");
        dex2.setScore(2);

        assertTrue( !dex1.equals(dex2) );
    }
}
