package gr.cytech.sendium.core.dlr;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "gr.cytech.sendium", importOptions = ImportOption.DoNotIncludeTests.class)
class DlrArchitectureTest {
    private static final String DLR_PACKAGE = "gr.cytech.sendium.core.dlr..";

    @ArchTest
    static final ArchRule dlrDoesNotDependOnProtocolHandlers = noClasses()
            .that().resideInAPackage(DLR_PACKAGE)
            .should().dependOnClassesThat()
            .resideInAnyPackage("gr.cytech.sendium.core.http..", "gr.cytech.sendium.core.smpp..");

    @ArchTest
    static final ArchRule storageBackendsAreOnlyUsedWithinDlr = classes()
            .that().areAssignableTo(DlrStorageBackend.class)
            .should().onlyHaveDependentClassesThat().resideInAPackage(DLR_PACKAGE);
}
