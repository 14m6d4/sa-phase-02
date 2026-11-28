package com.example.ticket.sales;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "com.example.ticket.sales", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

	@ArchTest
	static final ArchRule domainIsFrameworkFree = noClasses().that().resideInAPackage("..domain..")
		.should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "jakarta..", "..adapter..");

	/** #23: a TransactionTemplate is only built by WriteTransactions, which sets lock_timeout first. */
	@ArchTest
	static final ArchRule writesGoThroughWriteTransactions = noClasses().that()
		.doNotHaveFullyQualifiedName("com.example.ticket.sales.adapter.persistence.WriteTransactions")
		.should().dependOnClassesThat().areAssignableTo("org.springframework.transaction.support.TransactionTemplate");
}
