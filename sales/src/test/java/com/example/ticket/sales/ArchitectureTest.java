package com.example.ticket.sales;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaAnnotation;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "com.example.ticket.sales", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

	@ArchTest
	static final ArchRule domainIsFrameworkFree = noClasses().that().resideInAPackage("..domain..")
		.should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "jakarta..", "..adapter..");

	/** #23: only WriteTransactions opens a transaction by hand, and it sets lock_timeout first. */
	@ArchTest
	static final ArchRule writesGoThroughWriteTransactions = noClasses().that()
		.doNotHaveFullyQualifiedName("com.example.ticket.sales.adapter.persistence.WriteTransactions")
		.should().dependOnClassesThat(assignableTo(TransactionTemplate.class).or(assignableTo(PlatformTransactionManager.class)));

	/** A declared transaction would skip lock_timeout, so only a read-only one is allowed. */
	@ArchTest
	static final ArchRule declaredTransactionsOnlyRead = noMethods().should()
		.beAnnotatedWith(DescribedPredicate.<JavaAnnotation<?>>describe("@Transactional without readOnly = true",
				a -> a.getRawType().isEquivalentTo(Transactional.class) && !Boolean.TRUE.equals(a.get("readOnly").orElse(false))));

	@ArchTest
	static final ArchRule noClassWideTransactions = noClasses().should().beAnnotatedWith(Transactional.class);
}
