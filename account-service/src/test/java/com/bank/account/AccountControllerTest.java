package com.bank.account;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import com.bank.account.category.TransactionCategories;
import com.bank.account.savings.SavingsInterest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(AccountController.class)
@AutoConfigureMockMvc(addFilters = false) // tests validation and error mapping; security has its own tests
class AccountControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AccountService accountService;

    @MockitoBean
    private CustomerTransfers customerTransfers;

    @MockitoBean
    private AccountStatements accountStatements;

    @MockitoBean
    private SavingsInterest savingsInterest;

    @MockitoBean
    private TransactionSearch transactionSearch;

    @MockitoBean
    private TransactionCategories transactionCategories;

    @MockitoBean
    private com.bank.account.overdraft.Overdrafts overdrafts;

    @MockitoBean
    private com.bank.account.approval.Approvals approvals;

    @ParameterizedTest
    @ValueSource(strings = {"0", "0.00", "-5.00", "1.005", "123456789012345678.00", "null"})
    void invalidAmountsAreRejectedBeforeReachingTheService(String amount) throws Exception {
        mockMvc.perform(post("/api/accounts/1/deposit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\": " + amount + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.amount").exists());

        verifyNoInteractions(accountService);
    }

    @Test
    void overdraftReturns422() throws Exception {
        when(accountService.withdraw(eq(1L), any(BigDecimal.class)))
                .thenThrow(new InsufficientFundsException("Insufficient funds in account 000000000001."));

        mockMvc.perform(post("/api/accounts/1/withdraw")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\": 10.00}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail", containsString("Insufficient funds")));
    }

    @Test
    void unknownAccountTypeReturns400() throws Exception {
        mockMvc.perform(post("/api/accounts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": 1, \"type\": \"GOLD\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        verifyNoInteractions(accountService);
    }
}
