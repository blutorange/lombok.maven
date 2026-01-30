package org.projectlombok.test_test;

import lombok.Data;
//import lombok.NonNull;

import jakarta.validation.constraints.NotNull;

@Data
public class NullDataExample {

    @NotNull //@NonNull
    private String dataOne;

    @NotNull
    private String dataTwo;
}

