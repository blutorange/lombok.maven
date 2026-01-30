
module org.projectlombok.test_test {
    requires static lombok;
    requires org.projectlombok.test;
    requires org.junit.jupiter.api;
    requires jakarta.validation;
    opens org.projectlombok.test_test to org.junit.platform.commons;
}