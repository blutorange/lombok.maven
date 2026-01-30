module org.projectlombok.test {
    requires static lombok;
    requires org.slf4j;
    requires jakarta.xml.bind;
    requires jakarta.validation;
    exports org.projectlombok.test;
}