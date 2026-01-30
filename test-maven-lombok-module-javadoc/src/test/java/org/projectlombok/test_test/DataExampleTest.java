package org.projectlombok.test_test;

import lombok.val;
import org.junit.jupiter.api.Test;
import org.projectlombok.test.DataExample;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class DataExampleTest {

    @Test
    public void testDataExample() {
        val name = "MyData";
        val de = new DataExample(name);
        assertEquals(de.getName(), name);
    }

}
